"""Device transfer relay: one-word codes for moving a library between phones.

Spec: docs/specs/device-transfer.md §6. Contract: contracts/transfer/relay.v1.json.

The payload is an opaque DEFLATE blob of the listener's library. It is never logged,
never inspected, served only while its word is live (15 minutes), and deleted on
completion, cancellation or the first request that finds it expired. Words, owner
tokens and payload bytes never appear in logs.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import logging
import os
import secrets
import time
from dataclasses import dataclass, field, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Optional, Protocol

from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response, status

LIVE_SECONDS = 15 * 60
REST_SECONDS = 24 * 60 * 60
MAX_BYTES = 4 * 1024 * 1024
CHUNK_BYTES = 900_000
PHONE_LIMIT = (5, 15 * 60)
GLOBAL_LIMIT = (30, 60 * 60)
SEND_LIMIT = (10, 60 * 60)
CLAIM_ATTEMPTS = 40
SWEEP_LIMIT = 20

NOT_FOUND = "No transfer with that word"
TOO_MANY_TRIES = "Too many tries"
TOO_MANY_TRANSFERS = "Too many transfers"
TOO_LARGE = "Transfer is too large"
NO_WORD_FREE = "No transfer words are free"

LIVE_STATUSES = ("waiting", "downloaded")
OWNER_HEADER = "X-Transfer-Owner"

logger = logging.getLogger("podwash.transfers")


def load_words(path: Path | None = None) -> list[str]:
    source = path or Path(__file__).with_name("transfer_words.txt")
    return [line.strip() for line in source.read_text(encoding="utf-8").splitlines() if line.strip()]


def normalize(word: str) -> str:
    return word.strip().lower()


def owner_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class TransferRecord:
    word: str
    status: str  # uploading | waiting | downloaded | completed | expired | cancelled
    owner_hash: str
    created_at: float
    expires_at: float
    rest_until: float
    size: int = 0
    chunk_count: int = 0
    ended_at: float | None = None

    def is_live(self, now: float) -> bool:
        return self.status in LIVE_STATUSES and now < self.expires_at

    def visible_status(self, now: float) -> str:
        if self.status in ("uploading", *LIVE_STATUSES) and now >= self.expires_at:
            return "expired"
        return "waiting" if self.status == "uploading" else self.status


class TransferStore(Protocol):
    async def claim(self, record: TransferRecord, now: float) -> bool:
        """Creates ``record`` if its word is free (absent, or rested until <= now)."""
        ...

    async def get(self, word: str) -> TransferRecord | None: ...
    async def save(self, record: TransferRecord) -> None: ...
    async def put_payload(self, word: str, chunks: list[bytes], purge_at: float) -> None: ...
    async def get_payload(self, word: str, chunk_count: int) -> bytes | None: ...
    async def delete_payload(self, word: str) -> None: ...
    async def expired_payloads(self, now: float, limit: int) -> list[str]: ...
    async def hits(self, key: str, now: float, window: float) -> list[float]: ...
    async def add_hit(self, key: str, now: float, window: float) -> None: ...


class MemoryTransferStore:
    def __init__(self) -> None:
        self.records: dict[str, TransferRecord] = {}
        self.payloads: dict[str, list[bytes]] = {}
        self.guards: dict[str, list[float]] = {}

    async def claim(self, record: TransferRecord, now: float) -> bool:
        current = self.records.get(record.word)
        if current is not None and current.rest_until > now:
            return False
        self.payloads.pop(record.word, None)
        self.records[record.word] = record
        return True

    async def get(self, word: str) -> TransferRecord | None:
        return self.records.get(word)

    async def save(self, record: TransferRecord) -> None:
        self.records[record.word] = record

    async def put_payload(self, word: str, chunks: list[bytes], purge_at: float) -> None:
        self.payloads[word] = list(chunks)

    async def get_payload(self, word: str, chunk_count: int) -> bytes | None:
        chunks = self.payloads.get(word)
        if chunks is None or len(chunks) != chunk_count:
            return None
        return b"".join(chunks)

    async def delete_payload(self, word: str) -> None:
        self.payloads.pop(word, None)

    async def expired_payloads(self, now: float, limit: int) -> list[str]:
        words = [word for word in self.payloads if (record := self.records.get(word)) is None or record.expires_at <= now]
        return words[:limit]

    async def hits(self, key: str, now: float, window: float) -> list[float]:
        return [hit for hit in self.guards.get(key, []) if hit > now - window]

    async def add_hit(self, key: str, now: float, window: float) -> None:
        self.guards[key] = [*(await self.hits(key, now, window)), now]


def _timestamp(value: float) -> datetime:
    return datetime.fromtimestamp(value, tz=timezone.utc)


class FirestoreTransferStore:
    """Firestore storage. Configure TTL on ``purge_at`` for ``transfer_codes``, the
    ``chunks`` collection group and ``transfer_guards`` (spec §6.4)."""

    def __init__(self) -> None:
        from google.cloud import firestore
        self.firestore = firestore
        self.client = firestore.Client()
        self.codes = self.client.collection("transfer_codes")
        self.guards = self.client.collection("transfer_guards")

    @staticmethod
    def _record(word: str, document: dict[str, Any]) -> TransferRecord:
        def seconds(name: str) -> float | None:
            value = document.get(name)
            return value.timestamp() if value is not None else None

        return TransferRecord(
            word=word,
            status=document.get("status", "expired"),
            owner_hash=document.get("owner_hash", ""),
            created_at=seconds("created_at") or 0.0,
            expires_at=seconds("expires_at") or 0.0,
            rest_until=seconds("rest_until") or 0.0,
            size=int(document.get("size", 0)),
            chunk_count=int(document.get("chunk_count", 0)),
            ended_at=seconds("ended_at"),
        )

    @staticmethod
    def _document(record: TransferRecord) -> dict[str, Any]:
        return {
            "status": record.status,
            "owner_hash": record.owner_hash,
            "created_at": _timestamp(record.created_at),
            "expires_at": _timestamp(record.expires_at),
            "rest_until": _timestamp(record.rest_until),
            "purge_at": _timestamp(record.rest_until),
            "size": record.size,
            "chunk_count": record.chunk_count,
            "ended_at": _timestamp(record.ended_at) if record.ended_at is not None else None,
        }

    async def claim(self, record: TransferRecord, now: float) -> bool:
        reference = self.codes.document(record.word)
        firestore = self.firestore

        def run() -> bool:
            transaction = self.client.transaction()

            @firestore.transactional
            def transact(transaction: Any) -> bool:
                snapshot = reference.get(transaction=transaction)
                if snapshot.exists:
                    rest_until = snapshot.to_dict().get("rest_until")
                    if rest_until is not None and rest_until.timestamp() > now:
                        return False
                transaction.set(reference, self._document(record))
                return True

            return transact(transaction)

        claimed = await asyncio.to_thread(run)
        if claimed:
            await self.delete_payload(record.word)
        return claimed

    async def get(self, word: str) -> TransferRecord | None:
        snapshot = await asyncio.to_thread(self.codes.document(word).get)
        return self._record(word, snapshot.to_dict()) if snapshot.exists else None

    async def save(self, record: TransferRecord) -> None:
        await asyncio.to_thread(self.codes.document(record.word).set, self._document(record), merge=True)

    async def put_payload(self, word: str, chunks: list[bytes], purge_at: float) -> None:
        def run() -> None:
            batch = self.client.batch()
            collection = self.codes.document(word).collection("chunks")
            for index, chunk in enumerate(chunks):
                batch.set(collection.document(str(index)), {"data": chunk, "purge_at": _timestamp(purge_at)})
            batch.update(self.codes.document(word), {"payload_expires_at": _timestamp(purge_at)})
            batch.commit()

        await asyncio.to_thread(run)

    async def get_payload(self, word: str, chunk_count: int) -> bytes | None:
        collection = self.codes.document(word).collection("chunks")

        def run() -> bytes | None:
            parts = []
            for index in range(chunk_count):
                snapshot = collection.document(str(index)).get()
                if not snapshot.exists:
                    return None
                parts.append(bytes(snapshot.to_dict()["data"]))
            return b"".join(parts)

        return await asyncio.to_thread(run)

    async def delete_payload(self, word: str) -> None:
        firestore = self.firestore
        collection = self.codes.document(word).collection("chunks")

        def run() -> None:
            for snapshot in collection.list_documents():
                snapshot.delete()
            reference = self.codes.document(word)
            if reference.get().exists:
                reference.update({"payload_expires_at": firestore.DELETE_FIELD})

        await asyncio.to_thread(run)

    async def expired_payloads(self, now: float, limit: int) -> list[str]:
        def run() -> list[str]:
            query = self.codes.where("payload_expires_at", "<", _timestamp(now)).limit(limit)
            return [snapshot.id for snapshot in query.stream()]

        return await asyncio.to_thread(run)

    async def hits(self, key: str, now: float, window: float) -> list[float]:
        snapshot = await asyncio.to_thread(self.guards.document(key).get)
        values = snapshot.to_dict().get("hits", []) if snapshot.exists else []
        return [float(hit) for hit in values if float(hit) > now - window]

    async def add_hit(self, key: str, now: float, window: float) -> None:
        reference = self.guards.document(key)
        firestore = self.firestore

        def run() -> None:
            transaction = self.client.transaction()

            @firestore.transactional
            def transact(transaction: Any) -> None:
                snapshot = reference.get(transaction=transaction)
                values = snapshot.to_dict().get("hits", []) if snapshot.exists else []
                kept = [float(hit) for hit in values if float(hit) > now - window][-100:]
                transaction.set(reference, {"hits": [*kept, now], "purge_at": _timestamp(now + window)})

            transact(transaction)

        await asyncio.to_thread(run)


class TransferError(Exception):
    def __init__(self, http_status: int, detail: str, retry_after: int | None = None) -> None:
        super().__init__(detail)
        self.http_status = http_status
        self.detail = detail
        self.retry_after = retry_after


@dataclass
class Created:
    word: str
    expires_at_ms: int
    owner_token: str


@dataclass
class TransferService:
    store: TransferStore
    words: list[str]
    clock: Callable[[], float] = time.time
    rng: secrets.SystemRandom = field(default_factory=secrets.SystemRandom)

    def __post_init__(self) -> None:
        self.word_set = set(self.words)

    # Guards -----------------------------------------------------------------

    async def _check_limit(self, key: str, limit: tuple[int, int], now: float, detail: str) -> None:
        count, window = limit
        hits = await self.store.hits(key, now, window)
        if len(hits) >= count:
            retry_after = max(1, int(min(hits) + window - now) + 1)
            raise TransferError(status.HTTP_429_TOO_MANY_REQUESTS, detail, retry_after)

    async def _check_guesses(self, caller: str, now: float) -> None:
        await self._check_limit(f"uid:{caller}", PHONE_LIMIT, now, TOO_MANY_TRIES)
        await self._check_limit("global", GLOBAL_LIMIT, now, TOO_MANY_TRIES)

    async def _miss(self, caller: str, now: float) -> TransferError:
        await self.store.add_hit(f"uid:{caller}", now, PHONE_LIMIT[1])
        await self.store.add_hit("global", now, GLOBAL_LIMIT[1])
        logger.info("transfer_miss")
        return TransferError(status.HTTP_404_NOT_FOUND, NOT_FOUND)

    # Lifecycle ----------------------------------------------------------------

    async def _end(self, record: TransferRecord, new_status: str, ended_at: float) -> TransferRecord:
        await self.store.delete_payload(record.word)
        ended = replace(record, status=new_status, ended_at=ended_at, rest_until=ended_at + REST_SECONDS, chunk_count=0)
        await self.store.save(ended)
        return ended

    async def _expire_if_needed(self, record: TransferRecord | None, now: float) -> TransferRecord | None:
        if record is not None and record.visible_status(now) == "expired" and record.status != "expired":
            return await self._end(record, "expired", record.expires_at)
        return record

    async def _sweep(self, now: float) -> None:
        for word in await self.store.expired_payloads(now, SWEEP_LIMIT):
            await self._expire_if_needed(await self.store.get(word), now)
            await self.store.delete_payload(word)

    # Endpoints ----------------------------------------------------------------

    async def create(self, caller: str, payload: bytes) -> Created:
        if len(payload) > MAX_BYTES:
            raise TransferError(status.HTTP_413_REQUEST_ENTITY_TOO_LARGE, TOO_LARGE)
        if not payload:
            raise TransferError(status.HTTP_400_BAD_REQUEST, "Transfer is empty")
        now = self.clock()
        await self._check_limit(f"send:{caller}", SEND_LIMIT, now, TOO_MANY_TRANSFERS)
        await self._sweep(now)
        token = secrets.token_urlsafe(32)
        chunks = [payload[index:index + CHUNK_BYTES] for index in range(0, len(payload), CHUNK_BYTES)]
        expires_at = now + LIVE_SECONDS
        candidates = self.rng.sample(self.words, min(CLAIM_ATTEMPTS, len(self.words)))
        for word in candidates:
            record = TransferRecord(
                word=word, status="uploading", owner_hash=owner_hash(token), created_at=now,
                expires_at=expires_at, rest_until=expires_at + REST_SECONDS, size=len(payload), chunk_count=len(chunks),
            )
            if await self.store.claim(record, now):
                await self.store.put_payload(word, chunks, expires_at)
                await self.store.save(replace(record, status="waiting"))
                await self.store.add_hit(f"send:{caller}", now, SEND_LIMIT[1])
                logger.info("transfer_created size=%d chunks=%d", len(payload), len(chunks))
                return Created(word=word, expires_at_ms=int(expires_at * 1000), owner_token=token)
        logger.warning("transfer_no_word_free attempts=%d", len(candidates))
        raise TransferError(status.HTTP_503_SERVICE_UNAVAILABLE, NO_WORD_FREE)

    async def fetch(self, caller: str, word: str) -> bytes:
        now = self.clock()
        await self._check_guesses(caller, now)
        word = normalize(word)
        if word not in self.word_set:
            raise await self._miss(caller, now)
        record = await self._expire_if_needed(await self.store.get(word), now)
        if record is None or not record.is_live(now):
            raise await self._miss(caller, now)
        payload = await self.store.get_payload(word, record.chunk_count)
        if payload is None:
            raise await self._miss(caller, now)
        if record.status == "waiting":
            await self.store.save(replace(record, status="downloaded"))
        logger.info("transfer_fetched size=%d", len(payload))
        return payload

    async def complete(self, caller: str, word: str) -> None:
        now = self.clock()
        await self._check_guesses(caller, now)
        word = normalize(word)
        if word not in self.word_set:
            raise await self._miss(caller, now)
        record = await self._expire_if_needed(await self.store.get(word), now)
        if record is None or not record.is_live(now):
            raise await self._miss(caller, now)
        await self._end(record, "completed", now)
        logger.info("transfer_completed")

    async def _owned(self, word: str, token: str | None) -> TransferRecord:
        record = await self.store.get(normalize(word))
        if record is None or not token or not hmac.compare_digest(record.owner_hash, owner_hash(token)):
            raise TransferError(status.HTTP_404_NOT_FOUND, NOT_FOUND)
        return record

    async def status(self, word: str, token: str | None) -> dict[str, Any]:
        now = self.clock()
        record = await self._expire_if_needed(await self._owned(word, token), now)
        assert record is not None
        return {"status": record.visible_status(now), "expires_at": int(record.expires_at * 1000)}

    async def cancel(self, word: str, token: str | None) -> None:
        now = self.clock()
        record = await self._owned(word, token)
        if record.is_live(now) or record.status == "uploading":
            await self._end(record, "cancelled", now)
            logger.info("transfer_cancelled")


def transfer_service_from_environment() -> TransferService:
    store: TransferStore = MemoryTransferStore() if os.environ.get("PODWASH_USE_MEMORY_CACHE") == "true" else FirestoreTransferStore()
    return TransferService(store, load_words())


async def transfer_caller(
    request: Request,
    x_firebase_appcheck: Optional[str] = Header(default=None),
    authorization: Optional[str] = Header(default=None),
) -> str:
    """Verifies App Check and Firebase Auth and returns the anonymous UID (the "phone")."""
    if os.environ.get("PODWASH_AUTH_BYPASS") == "true":
        return request.client.host if request.client else "bypass"
    if not x_firebase_appcheck or not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="App Check and Firebase Auth are required")
    try:
        import firebase_admin
        from firebase_admin import app_check, auth
        if not firebase_admin._apps:
            firebase_admin.initialize_app()
        app_check.verify_token(x_firebase_appcheck)
        decoded = auth.verify_id_token(authorization.removeprefix("Bearer "))
    except Exception as error:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid Firebase credential") from error
    uid = decoded.get("uid") if isinstance(decoded, dict) else None
    if not uid:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid Firebase credential")
    return uid


router = APIRouter()


def _service(request: Request) -> TransferService:
    return request.app.state.transfers


def _raise(error: TransferError) -> None:
    headers = {"Retry-After": str(error.retry_after)} if error.retry_after is not None else None
    raise HTTPException(status_code=error.http_status, detail=error.detail, headers=headers) from error


@router.post("/v1/transfers")
async def create_transfer(request: Request, caller: str = Depends(transfer_caller)) -> dict[str, Any]:
    if int(request.headers.get("content-length", "0") or 0) > MAX_BYTES:
        _raise(TransferError(status.HTTP_413_REQUEST_ENTITY_TOO_LARGE, TOO_LARGE))
    body = await request.body()
    try:
        created = await _service(request).create(caller, body)
    except TransferError as error:
        _raise(error)
    return {"word": created.word, "expires_at": created.expires_at_ms, "owner_token": created.owner_token}


@router.get("/v1/transfers/{word}")
async def fetch_transfer(word: str, request: Request, caller: str = Depends(transfer_caller)) -> Response:
    try:
        payload = await _service(request).fetch(caller, word)
    except TransferError as error:
        _raise(error)
    return Response(content=payload, media_type="application/octet-stream", headers={"Cache-Control": "no-store"})


@router.post("/v1/transfers/{word}/complete", status_code=status.HTTP_204_NO_CONTENT)
async def complete_transfer(word: str, request: Request, caller: str = Depends(transfer_caller)) -> Response:
    try:
        await _service(request).complete(caller, word)
    except TransferError as error:
        _raise(error)
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.get("/v1/transfers/{word}/status")
async def transfer_status(
    word: str,
    request: Request,
    _: str = Depends(transfer_caller),
    x_transfer_owner: Optional[str] = Header(default=None),
) -> dict[str, Any]:
    try:
        return await _service(request).status(word, x_transfer_owner)
    except TransferError as error:
        _raise(error)
        raise


@router.delete("/v1/transfers/{word}", status_code=status.HTTP_204_NO_CONTENT)
async def cancel_transfer(
    word: str,
    request: Request,
    _: str = Depends(transfer_caller),
    x_transfer_owner: Optional[str] = Header(default=None),
) -> Response:
    try:
        await _service(request).cancel(word, x_transfer_owner)
    except TransferError as error:
        _raise(error)
    return Response(status_code=status.HTTP_204_NO_CONTENT)
