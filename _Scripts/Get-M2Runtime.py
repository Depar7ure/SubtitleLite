"""Prepare the pinned official ARM64 inference runtime without installing software."""
import hashlib
from pathlib import Path
import tarfile
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1] / "work" / "sherpa"
RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/"
SHERPA_SRC = "https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v1.13.8/"
ORT_SRC = "https://raw.githubusercontent.com/microsoft/onnxruntime/v1.28.2/"
ARCHIVE = "sherpa-onnx-v1.13.8-android.tar.bz2"
FILES = [
    (ARCHIVE, RELEASE + ARCHIVE, "2ff63469a71cb6009aa2e3ed5f4a670f8abdcbe4bb9ffd23776afc792a6b4f44"),
    ("c-api.h", SHERPA_SRC + "sherpa-onnx/c-api/c-api.h", "2a1b95084be8fd1deb3228fcad2fd3f7f0258b64582f7402281ec174c7b7f4ce"),
]
LIBRARIES = {
    "jniLibs/arm64-v8a/libsherpa-onnx-c-api.so": "c85e2382e2ca12b0513826be926eaccfea896b4cbf568182e287671ba526f80d",
    "jniLibs/arm64-v8a/libonnxruntime.so": "33847ad43bffe204699fd4a27f7f3603452a8cdaf2f9a44983a0bc31ffcf2da1",
}
NOTICES = {
    "Sherpa-ONNX-LICENSE.txt": SHERPA_SRC + "LICENSE",
    "ONNX-Runtime-1.28.2-LICENSE.txt": ORT_SRC + "LICENSE",
    "ONNX-Runtime-1.28.2-ThirdPartyNotices.txt": ORT_SRC + "ThirdPartyNotices.txt",
}


def store(path: Path, fetch, limit: int, expected: str | None = None) -> None:
    data = path.read_bytes() if path.is_file() else fetch(limit + 1)
    if not 0 < len(data) <= limit or (expected and hashlib.sha256(data).hexdigest() != expected):
        raise ValueError(f"Integrity check failed: {path.name}")
    if not path.is_file():
        path.parent.mkdir(exist_ok=True, parents=True)
        with path.open("xb") as output:
            output.write(data)


def download(url: str, limit: int) -> bytes:
    with urlopen(url, timeout=120) as response:
        return response.read(limit)


def main() -> None:
    for name, url, digest in FILES:
        store(ROOT / name, lambda limit: download(url, limit), 55_000_000, digest)
    with tarfile.open(ROOT / ARCHIVE, "r:bz2") as archive:
        for name, digest in LIBRARIES.items():
            member = archive.getmember("./" + name)
            if not member.isfile():
                raise ValueError(f"Expected regular library: {name}")
            source = archive.extractfile(member)
            if source is None:
                raise ValueError(f"Missing runtime member: {name}")
            with source:
                store(ROOT / name, source.read, 30_000_000, digest)
    for name, url in NOTICES.items():
        store(ROOT / "notices" / name, lambda limit: download(url, limit), 1_000_000)
    print("Sherpa-ONNX 1.13.8 ARM64 dependencies verified.")


if __name__ == "__main__":
    main()
