"""Dump one partition from a ColorOS OTA payload.bin (BE header variant).

usage: python tools/dump_payload_partition.py <ota-zip> <partition-name> <out-img>
"""
import io
import struct
import sys
import zipfile
import zlib

from payload_dumper import update_metadata_pb2


def main() -> None:
    ota_path, wanted, out_path = sys.argv[1], sys.argv[2], sys.argv[3]
    z = zipfile.ZipFile(ota_path)
    with z.open("payload.bin") as f:
        header = f.read(24)
        magic, version, manifest_size, sig_size = (
            header[:4],
            struct.unpack(">Q", header[4:12])[0],
            struct.unpack(">Q", header[12:20])[0],
            struct.unpack(">I", header[20:24])[0],
        )
        assert magic == b"CrAU", magic
        print(f"version={version} manifest={manifest_size} sig={sig_size}")
        manifest_data = f.read(manifest_size)
        manifest = update_metadata_pb2.DeltaArchiveManifest()
        manifest.ParseFromString(manifest_data)
        part = next((p for p in manifest.partitions if p.partition_name == wanted), None)
        if part is None:
            names = [p.partition_name for p in manifest.partitions]
            raise SystemExit(f"partition {wanted!r} not in {names}")
        out = open(out_path, "wb")
        handled = 0
        for op in part.operations:
            blob_start = 24 + manifest_size + sig_size
            f.seek(blob_start + op.data_offset)
            data = f.read(op.data_length) if op.data_length else b""
            if op.type == update_metadata_pb2.InstallOperation.REPLACE:
                out.write(data)
            elif op.type == update_metadata_pb2.InstallOperation.REPLACE_BZ:
                import bz2
                out.write(bz2.decompress(data))
            elif op.type == update_metadata_pb2.InstallOperation.REPLACE_XZ:
                import lzma
                dec = lzma.LZMADecompressor()
                out.write(dec.decompress(data))
            elif op.type == 11:  # REPLACE_BROTLI（旧版 protobuf 枚举缺失，用整数值）
                import brotli
                out.write(brotli.decompress(data))
            elif op.type == 6:  # IMGDIFF：仅记录位置，写零占位
                dst = sum(e.num_blocks for e in op.dst_extents) * manifest.block_size
                print(f"warn: IMGDIFF op {handled} (len={dst}), writing zeros")
                out.write(b"\0" * dst)
            elif op.type == update_metadata_pb2.InstallOperation.ZERO:
                total = sum(e.num_blocks for e in op.dst_extents) * manifest.block_size
                out.write(b"\0" * total)
            else:
                raise SystemExit(f"unsupported op type {op.type} in {wanted}")
            handled += 1
        out.close()
        print(f"done: {handled} ops -> {out_path}")


main()
