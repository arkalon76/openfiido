"""Convert protocol/fiido.yaml to the JSON that FiidoKit bundles.

Run it with the scanner's environment so YAML semantics match fiidoscan exactly
(pyyaml turns `0x27:` keys into the integer 39, which JSON then writes as "39"):

    cd scanner && uv run python ../app/Support/yaml2json.py ../protocol/fiido.yaml out.json

FiidoKit's loader accepts register keys as decimal strings ("39") or hex strings ("0x27"),
and `t2:` values as numbers, strings or lists. Keep this in sync with
YAMLConverter.script in Sources/FiidoKit/Protocol/ProtocolLoader.swift.
"""

import json
import sys

import yaml


def main() -> None:
    if len(sys.argv) not in (2, 3):
        sys.exit("usage: yaml2json.py <in.yaml> [out.json]")
    with open(sys.argv[1], encoding="utf-8") as f:
        data = yaml.safe_load(f)
    if len(sys.argv) == 3:
        with open(sys.argv[2], "w", encoding="utf-8") as out:
            json.dump(data, out, indent=1, default=str)
    else:
        json.dump(data, sys.stdout, indent=1, default=str)


if __name__ == "__main__":
    main()
