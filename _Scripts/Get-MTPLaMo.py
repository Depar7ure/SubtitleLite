"""Fetch or verify the official PLaMo 3 Translate GGUF for local Android import."""

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "work" / "mt-models" / "plamo-3-translate-0.8b-Q4_K_M.gguf"
SIZE = 573_126_848
SHA256 = "70891ec70dc7ab4205745a38307867c2881b99239f20327927633abfe4bc9ec6"
URL = (
    "https://modelscope.cn/api/v1/models/pfnet/plamo-3-translate-0.8b-GGUF/repo"
    "?Revision=master&FilePath=plamo-3-translate-0.8b-Q4_K_M.gguf"
)


def verify(path: Path) -> None:
    if not path.is_file() or path.stat().st_size != SIZE:
        raise ValueError("文件不存在或大小与固定模型不一致。")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while block := stream.read(1024 * 1024):
            digest.update(block)
    if digest.hexdigest() != SHA256:
        raise ValueError("GGUF SHA-256 与官方记录不一致。")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", nargs="?", type=Path, default=DEFAULT)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    target = args.file.expanduser()
    if not target.exists():
        if args.verify_only:
            raise SystemExit(f"找不到待校验文件：{target}")
        target.parent.mkdir(parents=True, exist_ok=True)
        partial = target.with_name(target.name + ".part")
        if target.exists() or partial.exists():
            raise SystemExit(f"目标或暂存文件已存在，不覆盖：{target}")
        print(f"从 ModelScope 官方仓库获取 {target.name}（{SIZE} 字节）…", flush=True)
        request = urllib.request.Request(URL, headers={"User-Agent": "SubtitleLite-model-fetch"})
        with urllib.request.urlopen(request, timeout=120) as response, partial.open("xb") as out:
            if response.status != 200:
                raise RuntimeError(f"Unexpected HTTP status: {response.status}")
            received = 0
            next_report = 64 * 1024 * 1024
            while chunk := response.read(1024 * 1024):
                received += len(chunk)
                if received > SIZE:
                    raise RuntimeError("下载超过固定模型大小。")
                out.write(chunk)
                if received >= next_report:
                    print(f"  {received // (1024 * 1024)} MiB / {SIZE // (1024 * 1024)} MiB", flush=True)
                    next_report += 64 * 1024 * 1024
        if partial.stat().st_size != SIZE:
            raise SystemExit("下载大小不符；保留 .part，不发布为模型。")
        try:
            verify(partial)
        except ValueError:
            raise SystemExit("下载后哈希不符；保留 .part，不发布为模型。")
        partial.rename(target)
    verify(target)
    print(f"SHA-256 verified: {SHA256}")
    print(f"模型文件：{target.resolve()}")
    print("手机端通过 SubtitleLite 的「模型管理」选择该 .gguf 文件导入。")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError) as error:
        print(f"失败：{error}", file=sys.stderr)
        raise SystemExit(1)
