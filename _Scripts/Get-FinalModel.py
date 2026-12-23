"""Verify and package the optional SenseVoiceSmall int8 model (Python 3.10+, stdlib)."""

import argparse
from collections.abc import Iterator
from contextlib import contextmanager
import hashlib
import http.client
import os
from pathlib import Path
import sys
import tempfile
from typing import BinaryIO
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, build_opener
import zipfile


WORK = Path(__file__).resolve().parents[1] / "work" / "final-model"
PACK = WORK / "SubtitleLite-SenseVoiceSmall-int8.zip"
PACK_SIZE = 239_549_959
PACK_HASH = "e6605169e11caf162b391bf14ef368b961bb11a1ea6d3a8d49224e8b344239e7"
REPO = "https://modelscope.cn/api/v1/models/poloniumrock/SenseVoiceSmallOnnx/repo"
REV = "04863049b3ce33537d791bf0ef11cfa6e92cb6b0"
FILES = (
    ("model.int8.onnx", 239_233_841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
    ("tokens.txt", 315_894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
)


class ModelScopeRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = urlsplit(newurl)
        host = target.hostname or ""
        if (target.scheme != "https" or target.port not in (None, 443)
                or target.username is not None
                or not (host == "modelscope.cn" or host.endswith(".modelscope.cn"))):
            raise ValueError("unexpected redirect outside ModelScope HTTPS")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def check(source: BinaryIO, name: str, size: int, sha: str, dest: BinaryIO | None = None) -> None:
    """流式核验大小与摘要，拒绝超限写入；仅校验成功后才允许发布文件。"""
    digest = hashlib.sha256()
    remaining = size
    while remaining:
        chunk = source.read(min(remaining, 1024 * 1024))
        if not chunk:
            raise ValueError(f"{name}: truncated")
        remaining -= len(chunk)
        digest.update(chunk)
        if dest is not None:
            dest.write(chunk)
    if source.read(1) or digest.hexdigest() != sha:
        raise ValueError(f"{name}: wrong size or SHA-256")


def verify(path: Path) -> None:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"expected a regular ZIP file: {path}")
    with path.open("rb") as src:
        check(src, PACK.name, PACK_SIZE, PACK_HASH)
        with zipfile.ZipFile(src) as archive:
            if archive.namelist() != [name for name, _, _ in FILES]:
                raise ValueError("unexpected ZIP entries")
            for name, size, sha in FILES:
                with archive.open(name) as stream:
                    check(stream, name, size, sha)


@contextmanager
def stage(target: Path) -> Iterator[Path]:
    """仅暂存普通文件；硬链接原子发布且不覆盖目标。"""
    with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".stage-", delete=False) as temp:
        candidate = Path(temp.name)
    try:
        yield candidate
        os.link(candidate, target)
    finally:
        candidate.unlink(missing_ok=True)


def build(offline: bool) -> None:
    weights = WORK / "weights"
    weights.mkdir(parents=True, exist_ok=True)
    for name, size, sha in FILES:
        path = weights / name
        if path.is_symlink():
            raise ValueError(f"refusing symlink: {name}")
        if path.is_file():
            continue  # 打包写入时同步核验缓存，不重复读取。
        if offline:
            raise FileNotFoundError(f"missing offline file: {name}")
        print(f"Downloading {name} ({size:,} bytes)", flush=True)
        url = f"{REPO}?Revision={REV}&FilePath={name}"
        with build_opener(ModelScopeRedirect()).open(url, timeout=600) as response:
            if response.status != 200 or response.headers.get("Content-Length") not in (None, str(size)):
                raise ValueError(f"{name}: invalid download status or length")
            with stage(path) as candidate, candidate.open("wb") as dst:
                check(response, name, size, sha, dst)

    with stage(PACK) as candidate:
        with zipfile.ZipFile(candidate, "w", allowZip64=False) as archive:
            for name, size, sha in FILES:
                entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
                entry.create_system = 3
                entry.external_attr = 0o100644 << 16
                entry.compress_type = zipfile.ZIP_STORED
                entry.file_size = size
                with (weights / name).open("rb") as src, archive.open(entry, "w") as dst:
                    check(src, name, size, sha, dst)
        verify(candidate)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--offline", action="store_true", help="use cached weights only")
    modes.add_argument("--verify-only", action="store_true", help="verify the existing ZIP without writing")
    args = parser.parse_args()
    try:
        if args.verify_only or PACK.exists() or PACK.is_symlink():
            verify(PACK)
        else:
            build(args.offline)
    except (OSError, ValueError, zipfile.BadZipFile, http.client.HTTPException) as error:
        print(f"SenseVoiceSmall pack failed: {error}", file=sys.stderr)
        return 1
    print(f"ZIP: {PACK}\nBytes: {PACK_SIZE}\nSHA-256: {PACK_HASH}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
