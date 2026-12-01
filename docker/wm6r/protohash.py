#!/usr/bin/env python3
"""Prints the SHA-256 of the game's message definitions as scripts/wm6r/extract-protos.py writes them (the .proto
files of a directory, every one by name and content; run before any other is put there), the same on the build machine and in the custom server's container
(docker/wm6r/entrypoint.sh): the server's code is built against one game version's messages, and a hash says whether
a deployer's wmn6r.exe has the same, without the image holding the definitions themselves.

  protohash.py <directory>
"""
import hashlib
import os
import sys


def main():
    directory = sys.argv[1]
    names = sorted(n for n in os.listdir(directory) if n.endswith(".proto"))
    if not names:
        sys.exit(f"no .proto files in {directory}")
    digest = hashlib.sha256()
    for name in names:
        with open(os.path.join(directory, name), "rb") as f:
            data = f.read()
        digest.update(name.encode() + b"\0" + str(len(data)).encode() + b"\0" + data)
    print(digest.hexdigest())


if __name__ == "__main__":
    main()
