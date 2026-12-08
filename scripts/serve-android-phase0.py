#!/usr/bin/env python3
"""Serve the pinned Phase 0 episode over an adb reverse tunnel."""

import argparse
import hashlib
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from xml.etree import ElementTree as Xml


def build_feed(port, episode, audio_length):
    channel_url = f"http://127.0.0.1:{port}"
    root = Xml.Element("rss", version="2.0")
    channel = Xml.SubElement(root, "channel")
    Xml.SubElement(channel, "title").text = "PodWash Phase 0"
    Xml.SubElement(channel, "link").text = channel_url
    Xml.SubElement(channel, "description").text = "Controlled podcast playback fixture"
    item = Xml.SubElement(channel, "item")
    Xml.SubElement(item, "title").text = "The quick brown fox"
    Xml.SubElement(item, "guid", isPermaLink="false").text = episode["id"]
    Xml.SubElement(item, "enclosure", url=f"{channel_url}/episode.wav", length=str(audio_length), type="audio/wav")
    return Xml.tostring(root, encoding="utf-8", xml_declaration=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    episode = json.loads((root / "contracts/phase0/core-loop.v1.json").read_text(encoding="utf-8"))["episode"]
    audio = (root / episode["audio"]).read_bytes()
    if hashlib.sha256(audio).hexdigest() != episode["sha256"]:
        raise SystemExit("Phase 0 audio does not match the pinned fixture")

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == "/feed.xml":
                payload = build_feed(self.server.server_port, episode, len(audio))
                content_type = "application/rss+xml"
            elif self.path == "/episode.wav":
                payload = audio
                content_type = "audio/wav"
            else:
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        print(f"Phase 0 feed: http://127.0.0.1:{server.server_port}/feed.xml", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
