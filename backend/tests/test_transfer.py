import asyncio
import json
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from app.main import app
from app.transfer import (
    CHUNK_BYTES,
    GLOBAL_LIMIT,
    LIVE_SECONDS,
    MAX_BYTES,
    PHONE_LIMIT,
    REST_SECONDS,
    SEND_LIMIT,
    MemoryTransferStore,
    TransferError,
    TransferService,
    load_words,
    transfer_caller,
)

ROOT = Path(__file__).resolve().parents[2]
CONTRACT = json.loads((ROOT / "contracts/transfer/relay.v1.json").read_text(encoding="utf-8"))
RESPONSES = CONTRACT["responses"]


class Clock:
    def __init__(self) -> None:
        self.now = 1_765_200_000.0

    def __call__(self) -> float:
        return self.now


def run(coroutine):
    return asyncio.run(coroutine)


class WordListTests(unittest.TestCase):
    def test_bundled_words_match_the_contract(self):
        contract = (ROOT / "contracts/transfer/words.v1.txt").read_text(encoding="utf-8")
        bundled = (ROOT / "backend/app/transfer_words.txt").read_text(encoding="utf-8")
        self.assertEqual(bundled, contract)

    def test_words_are_unique_lowercase_six_letters(self):
        words = load_words()
        self.assertGreaterEqual(len(words), 900)
        self.assertEqual(len(words), len(set(words)))
        for word in words:
            self.assertRegex(word, r"^[a-z]{6}$")


class ContractConstantTests(unittest.TestCase):
    def test_limits_and_lifetimes_match_the_contract(self):
        self.assertEqual(LIVE_SECONDS, CONTRACT["lifetimes"]["liveSeconds"])
        self.assertEqual(REST_SECONDS, CONTRACT["lifetimes"]["restSeconds"])
        self.assertEqual(MAX_BYTES, CONTRACT["payload"]["maxBytes"])
        self.assertEqual(CHUNK_BYTES, CONTRACT["payload"]["chunkBytes"])
        limits = CONTRACT["limits"]
        self.assertEqual(PHONE_LIMIT, (limits["wrongWordsPerPhone"]["count"], limits["wrongWordsPerPhone"]["windowSeconds"]))
        self.assertEqual(GLOBAL_LIMIT, (limits["wrongWordsGlobal"]["count"], limits["wrongWordsGlobal"]["windowSeconds"]))
        self.assertEqual(SEND_LIMIT, (limits["sendsPerPhone"]["count"], limits["sendsPerPhone"]["windowSeconds"]))

    def test_routes_match_the_contract(self):
        routes = {(method, route.path) for route in app.routes for method in getattr(route, "methods", set())}
        for entry in CONTRACT["paths"].values():
            self.assertIn((entry["method"], entry["path"]), routes)


class ServiceTests(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.store = MemoryTransferStore()
        self.service = TransferService(self.store, ["castle", "coffee", "bridge"], clock=self.clock)

    def assertError(self, coroutine, response_key):
        with self.assertRaises(TransferError) as caught:
            run(coroutine)
        expected = RESPONSES[response_key]
        self.assertEqual(caught.exception.http_status, expected["httpStatus"])
        self.assertEqual(caught.exception.detail, expected["detail"])
        return caught.exception

    def test_send_get_complete_deletes_the_payload(self):
        created = run(self.service.create("sender", b"library"))
        self.assertIn(created.word, ["castle", "coffee", "bridge"])
        self.assertEqual(created.expires_at_ms, int((self.clock.now + LIVE_SECONDS) * 1000))
        self.assertEqual(run(self.service.status(created.word, created.owner_token))["status"], "waiting")
        self.assertEqual(run(self.service.fetch("receiver", f"  {created.word.upper()} ")), b"library")
        self.assertEqual(run(self.service.status(created.word, created.owner_token))["status"], "downloaded")
        self.assertEqual(run(self.service.fetch("receiver", created.word)), b"library", "a retry may download again")
        run(self.service.complete("receiver", created.word))
        self.assertEqual(run(self.service.status(created.word, created.owner_token))["status"], "completed")
        self.assertNotIn(created.word, self.store.payloads)
        self.assertError(self.service.fetch("receiver", created.word), "notFound")

    def test_word_stops_working_after_fifteen_minutes_and_payload_is_deleted(self):
        created = run(self.service.create("sender", b"library"))
        self.clock.now += LIVE_SECONDS - 1
        self.assertEqual(run(self.service.fetch("receiver", created.word)), b"library")
        self.clock.now += 1
        self.assertError(self.service.fetch("receiver", created.word), "notFound")
        self.assertNotIn(created.word, self.store.payloads)
        self.assertEqual(run(self.service.status(created.word, created.owner_token))["status"], "expired")

    def test_every_miss_gets_the_same_answer(self):
        live = run(self.service.create("sender", b"library"))
        others = [word for word in ["castle", "coffee", "bridge"] if word != live.word]
        expired = TransferService(self.store, ["castle", "coffee", "bridge"], clock=self.clock)
        self.assertError(self.service.fetch("a", "zzzzzz"), "notFound")
        self.assertError(self.service.fetch("b", others[0]), "notFound")
        run(self.service.cancel(live.word, live.owner_token))
        self.assertError(expired.fetch("c", live.word), "notFound")

    def test_used_word_rests_for_a_day(self):
        service = TransferService(self.store, ["castle"], clock=self.clock)
        first = run(service.create("sender", b"one"))
        run(service.complete("receiver", first.word))
        self.assertError(service.create("sender", b"two"), "noWordFree")
        self.clock.now += REST_SECONDS - 1
        self.assertError(service.create("other", b"two"), "noWordFree")
        self.clock.now += 1
        self.assertEqual(run(service.create("other", b"two")).word, "castle")

    def test_expired_word_rests_a_day_after_it_expired(self):
        service = TransferService(self.store, ["castle"], clock=self.clock)
        run(service.create("sender", b"one"))
        self.clock.now += LIVE_SECONDS + REST_SECONDS - 1
        self.assertError(service.create("sender", b"two"), "noWordFree")
        self.clock.now += 1
        self.assertEqual(run(service.create("sender", b"two")).word, "castle")

    def test_phone_is_locked_after_five_wrong_words_even_for_a_right_word(self):
        created = run(self.service.create("sender", b"library"))
        for _ in range(PHONE_LIMIT[0]):
            self.assertError(self.service.fetch("guesser", "wrongs"), "notFound")
        error = self.assertError(self.service.fetch("guesser", created.word), "tooManyTries")
        self.assertEqual(error.retry_after, PHONE_LIMIT[1] + 1)
        self.assertEqual(run(self.service.fetch("someone-else", created.word)), b"library")
        self.clock.now += PHONE_LIMIT[1]
        later = run(TransferService(self.store, ["castle", "coffee", "bridge"], clock=self.clock).create("sender-2", b"later"))
        self.assertEqual(run(self.service.fetch("guesser", later.word)), b"later")

    def test_global_limit_stops_guessing_from_many_phones(self):
        created = run(self.service.create("sender", b"library"))
        for phone in range(GLOBAL_LIMIT[0]):
            self.assertError(self.service.fetch(f"phone-{phone}", "wrongs"), "notFound")
        self.assertError(self.service.fetch("fresh-phone", created.word), "tooManyTries")

    def test_complete_with_a_wrong_word_counts_as_a_guess(self):
        for _ in range(PHONE_LIMIT[0]):
            self.assertError(self.service.complete("guesser", "castle"), "notFound")
        self.assertError(self.service.complete("guesser", "castle"), "tooManyTries")

    def test_sends_are_limited_per_phone(self):
        service = TransferService(self.store, load_words(), clock=self.clock)
        for _ in range(SEND_LIMIT[0]):
            run(service.create("sender", b"x"))
        self.assertError(service.create("sender", b"x"), "tooManyTransfers")
        run(service.create("other", b"x"))

    def test_only_the_owner_can_read_status_or_cancel(self):
        created = run(self.service.create("sender", b"library"))
        self.assertError(self.service.status(created.word, "not-the-token"), "notFound")
        self.assertError(self.service.status(created.word, None), "notFound")
        self.assertError(self.service.cancel(created.word, "not-the-token"), "notFound")
        run(self.service.cancel(created.word, created.owner_token))
        self.assertEqual(run(self.service.status(created.word, created.owner_token))["status"], "cancelled")
        self.assertNotIn(created.word, self.store.payloads)

    def test_large_payload_is_chunked_and_reassembled(self):
        payload = bytes(range(256)) * ((CHUNK_BYTES * 2) // 256 + 10)
        created = run(self.service.create("sender", payload))
        self.assertEqual(len(self.store.payloads[created.word]), 3)
        self.assertEqual(run(self.service.fetch("receiver", created.word)), payload)

    def test_too_large_is_rejected(self):
        self.assertError(self.service.create("sender", b"x" * (MAX_BYTES + 1)), "tooLarge")

    def test_new_upload_sweeps_expired_payloads(self):
        created = run(self.service.create("sender", b"old"))
        self.clock.now += LIVE_SECONDS + 1
        run(self.service.create("sender", b"new"))
        self.assertNotIn(created.word, self.store.payloads)


class HttpTests(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.service = TransferService(MemoryTransferStore(), ["castle"], clock=self.clock)
        patches = [
            patch.object(app.state, "transfers", self.service, create=True),
            patch.dict(app.dependency_overrides, {transfer_caller: lambda: "phone"}),
        ]
        for item in patches:
            item.start()
            self.addCleanup(item.stop)
        self.client = TestClient(app)

    def test_round_trip_over_http(self):
        paths = CONTRACT["paths"]
        owner = CONTRACT["auth"]["ownerHeader"]
        created = self.client.post(paths["create"]["path"], content=b"\x01\x02payload", headers={"Content-Type": "application/octet-stream"})
        self.assertEqual(created.status_code, RESPONSES["created"]["httpStatus"])
        body = created.json()
        self.assertEqual(set(body), set(RESPONSES["created"]["example"]))
        word = body["word"]
        status_path = paths["status"]["path"].format(word=word)
        status_response = self.client.get(status_path, headers={owner: body["owner_token"]})
        self.assertEqual(status_response.json(), {"status": "waiting", "expires_at": body["expires_at"]})
        fetched = self.client.get(paths["fetch"]["path"].format(word=word))
        self.assertEqual(fetched.status_code, RESPONSES["fetched"]["httpStatus"])
        self.assertEqual(fetched.content, b"\x01\x02payload")
        self.assertEqual(fetched.headers["content-type"], CONTRACT["payload"]["contentType"])
        done = self.client.post(paths["complete"]["path"].format(word=word))
        self.assertEqual(done.status_code, RESPONSES["completed"]["httpStatus"])
        self.assertEqual(self.client.get(status_path, headers={owner: body["owner_token"]}).json()["status"], "completed")
        missing = self.client.get(paths["fetch"]["path"].format(word=word))
        self.assertEqual(missing.status_code, RESPONSES["notFound"]["httpStatus"])
        self.assertEqual(missing.json(), {"detail": RESPONSES["notFound"]["detail"]})

    def test_cancel_and_lockout_over_http(self):
        paths = CONTRACT["paths"]
        owner = CONTRACT["auth"]["ownerHeader"]
        body = self.client.post(paths["create"]["path"], content=b"payload").json()
        cancelled = self.client.delete(paths["cancel"]["path"].format(word=body["word"]), headers={owner: body["owner_token"]})
        self.assertEqual(cancelled.status_code, RESPONSES["cancelled"]["httpStatus"])
        for _ in range(PHONE_LIMIT[0]):
            self.client.get(paths["fetch"]["path"].format(word="castle"))
        locked = self.client.get(paths["fetch"]["path"].format(word="castle"))
        self.assertEqual(locked.status_code, RESPONSES["tooManyTries"]["httpStatus"])
        self.assertEqual(locked.json(), {"detail": RESPONSES["tooManyTries"]["detail"]})
        self.assertIn("retry-after", locked.headers)

    def test_unauthenticated_requests_are_rejected(self):
        with patch.dict(app.dependency_overrides, {}, clear=True):
            response = TestClient(app).get(CONTRACT["paths"]["fetch"]["path"].format(word="castle"))
        self.assertEqual(response.status_code, 401)


if __name__ == "__main__":
    unittest.main()
