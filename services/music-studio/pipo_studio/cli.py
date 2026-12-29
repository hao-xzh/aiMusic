"""Run the workstation locally; pairing is explicit and no public binding is implicit."""
from __future__ import annotations

import argparse
import json
import os

from .capabilities import capabilities
from .settings import Settings


def main():
    parser = argparse.ArgumentParser(description="Pipo 本地音乐制作工作站")
    parser.add_argument("command", choices=["serve", "pairing", "capabilities"], nargs="?", default="serve")
    parser.add_argument("--host", help="默认仅 127.0.0.1；局域网连接需显式指定")
    parser.add_argument("--port", type=int)
    args = parser.parse_args()
    if args.host:
        os.environ["PIPO_STUDIO_HOST"] = args.host
    if args.port:
        os.environ["PIPO_STUDIO_PORT"] = str(args.port)
    settings = Settings.from_env()
    settings.prepare()
    if args.command == "pairing":
        print(json.dumps({"host": settings.host, "port": settings.port, "token": settings.token()}, ensure_ascii=False))
    elif args.command == "capabilities":
        print(json.dumps(capabilities(settings), ensure_ascii=False, indent=2))
    else:
        import uvicorn
        uvicorn.run("pipo_studio.service:create_app", factory=True, host=settings.host, port=settings.port,
                    workers=1, limit_concurrency=32)


if __name__ == "__main__":
    main()
