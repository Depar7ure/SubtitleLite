"""Fetch and verify SubtitleLite M2 weights; build the fixed offline ZIP (stdlib only)."""

import argparse
import hashlib
import os
from pathlib import Path
import ssl
import sys
import tempfile
from typing import BinaryIO, NamedTuple
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPSHandler, HTTPRedirectHandler, Request, build_opener
import zipfile


PROJECT = Path(__file__).resolve().parents[1]
WORK = PROJECT / "work" / "m2-models"
ZIP = WORK / "SubtitleLite-M2-models.zip"
MODELSCOPE = "https://modelscope.cn/api/v1/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
MODELSCOPE_REV = "fe4123ca09cd7efaef00fe0ed88219211bc5b77e"
HF_REV = "fba88cd2e921609e7675c3aaf51e0b9b295da4bc"
ZIP_BYTES = 200_078_837
ZIP_SHA256 = "c31aa50088252d93430412fa403e7e66bdc1bc83fdad11f38ffb4b2fdb287d8a"
CHUNK = 1024 * 1024
READ_TIMEOUT_SECONDS = 600


class Model(NamedTuple):
    local: str
    upstream: str
    size: int
    sha256: str

    @property
    def url(self) -> str:
        if self.local == "silero_vad.onnx":
            return f"https://huggingface.co/csukuangfj/vad/resolve/{HF_REV}/{self.upstream}"
        query = urlencode({"Revision": MODELSCOPE_REV, "FilePath": self.upstream})
        return f"{MODELSCOPE}/repo?{query}"


MODELS = (
    Model("encoder.onnx", "encoder-epoch-99-avg-1.int8.onnx", 181_895_032,
          "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
    Model("decoder.onnx", "decoder-epoch-99-avg-1.int8.onnx", 13_091_040,
          "1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa"),
    Model("joiner.onnx", "joiner-epoch-99-avg-1.int8.onnx", 3_228_404,
          "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
    Model("tokens.txt", "tokens.txt", 56_317,
          "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3"),
    Model("silero_vad.onnx", "silero_vad.onnx", 1_807_522,
          "a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28"),
)


class OfficialHttpsRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        source = urlsplit(req.full_url)
        target = urlsplit(newurl)
        # 下载允许官方对象存储跳转，但不允许降级为 HTTP 或跳出该官方域。
        if source.hostname == "modelscope.cn" or (source.hostname or "").endswith(".modelscope.cn"):
            domains = ("modelscope.cn",)
        else:
            domains = ("huggingface.co", "hf.co")
        host = target.hostname or ""
        if (target.scheme != "https" or target.username is not None or target.port not in (None, 443)
                or not any(host == domain or host.endswith("." + domain) for domain in domains)):
            raise ValueError("download redirected outside its official HTTPS domains")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def verify_stream(source: BinaryIO, name: str, size: int, expected: str,
                  output: BinaryIO | None = None) -> str:
    """计算并核对精确长度和 SHA-256，不将超限数据写入磁盘。"""
    digest = hashlib.sha256()
    remaining = size
    while remaining:
        chunk = source.read(min(CHUNK, remaining))
        if not chunk:
            raise ValueError(f"{name}: truncated (expected {size} bytes)")
        digest.update(chunk)
        if output is not None:
            output.write(chunk)
        remaining -= len(chunk)
    if source.read(1):
        raise ValueError(f"{name}: larger than {size} bytes")
    value = digest.hexdigest()
    if value != expected:
        raise ValueError(f"{name}: SHA-256 mismatch: {value}")
    return value


def download_missing(model: Model, offline: bool) -> Path:
    path = WORK / "weights" / model.local
    if path.is_symlink():
        raise ValueError(f"{path.name}: refusing a symbolic link")
    if path.exists():
        with path.open("rb") as source:
            verify_stream(source, model.local, model.size, model.sha256)
        print(f"Verified cached {model.local}", flush=True)
        return path
    if offline:
        raise FileNotFoundError(f"missing offline model: {path}")
    opener = build_opener(OfficialHttpsRedirect(), HTTPSHandler(context=ssl.create_default_context()))
    request = Request(model.url, headers={"User-Agent": "SubtitleLite-M2-ModelPack/1", "Accept-Encoding": "identity"})
    print(f"Downloading {model.local} ({model.size:,} bytes)", flush=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".download-", delete=False) as temp:
        temp_path = Path(temp.name)
        try:
            with temp, opener.open(request, timeout=READ_TIMEOUT_SECONDS) as response:
                claimed = response.headers.get("Content-Length")
                if response.status != 200 or (claimed is not None and claimed != str(model.size)):
                    raise ValueError(f"{model.local}: unexpected download status or size")
                verify_stream(response, model.local, model.size, model.sha256, temp)
                temp.flush()
                os.fsync(temp.fileno())
            # 仅发布已验证文件；并发或既有目标均不覆盖。
            os.link(temp_path, path)
        finally:
            temp_path.unlink(missing_ok=True)
    return path


def verify_zip(path: Path) -> str:
    with path.open("rb") as source:
        digest = verify_stream(source, path.name, ZIP_BYTES, ZIP_SHA256)
    with zipfile.ZipFile(path) as archive:
        entries = archive.infolist()
        if [entry.filename for entry in entries] != [model.local for model in MODELS]:
            raise ValueError("ZIP does not contain exactly the five expected root files in order")
        if archive.comment:
            raise ValueError("ZIP archive comment is not allowed")
        for entry, model in zip(entries, MODELS):
            if (entry.is_dir() or entry.orig_filename != model.local or entry.flag_bits != 0
                    or entry.compress_type != zipfile.ZIP_STORED or entry.comment or entry.extra
                    or entry.file_size != model.size or entry.compress_size != model.size):
                raise ValueError(f"invalid ZIP entry: {model.local}")
            with archive.open(entry) as source:
                verify_stream(source, model.local, model.size, model.sha256)
    return digest


def build_zip(paths: list[Path]) -> str:
    with tempfile.NamedTemporaryFile(dir=WORK, prefix=".zip-", delete=False) as temp:
        temp_path = Path(temp.name)
        try:
            with temp, zipfile.ZipFile(temp, "w", allowZip64=False) as archive:
                for path, model in zip(paths, MODELS):
                    entry = zipfile.ZipInfo(model.local, (1980, 1, 1, 0, 0, 0))
                    entry.create_system = 3
                    entry.external_attr = 0o100644 << 16
                    entry.file_size = model.size
                    with path.open("rb") as source, archive.open(entry, "w") as target:
                        verify_stream(source, model.local, model.size, model.sha256, target)
            digest = verify_zip(temp_path)
            os.link(temp_path, ZIP)
            return digest
        finally:
            temp_path.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--offline", action="store_true", help="build using verified weights in work only")
    mode.add_argument("--verify-only", action="store_true", help="verify the existing ZIP without downloading")
    args = parser.parse_args()

    try:
        if ZIP.is_symlink():
            raise ValueError("refusing a symbolic link in place of the ZIP")
        if args.verify_only or ZIP.exists():
            digest = verify_zip(ZIP)
        else:
            (WORK / "weights").mkdir(parents=True, exist_ok=True)
            digest = build_zip([download_missing(model, args.offline) for model in MODELS])
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        print(f"Model pack failed: {exc}", file=sys.stderr)
        return 1
    print(f"ZIP: {ZIP}\nBytes: {ZIP_BYTES}\nSHA-256: {digest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
