#!/usr/bin/env python3
# Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>. All rights reserved.
# Sūci Lake. Proprietary: see the LICENSE file at the root of this repository.
"""A table this library wrote, read by the format's other implementation (the parity kit's step foreign-engine-read; TckRunner runs it under
uv with the pins of interop-pins.txt and foreign-pins.txt): delta-rs for a Delta table, pyiceberg for an Iceberg one.

    foreign_read.py FORMAT TABLE_DIR [COLUMN ...]     # FORMAT delta | iceberg; one JSON object on stdout: {"rows": [[id, doc, COLUMN ...], ...]}

Rows are sorted by id; dates, instants and decimals print as text, so the two engines' answers compare. Ends with os._exit: delta-rs's
runtime can hold the interpreter open at exit."""
import datetime
import decimal
import json
import os
import sys


def plain(v):
    if isinstance(v, (datetime.date, datetime.datetime)):
        return v.isoformat()
    if isinstance(v, decimal.Decimal):
        return str(v)
    return v


def read(fmt, table, columns):
    wanted = ["id", "doc"] + columns
    if fmt == "delta":
        from deltalake import DeltaTable
        t = DeltaTable(table).to_pyarrow_table(columns=wanted)
    else:
        from pyiceberg.table import StaticTable
        hint = open(os.path.join(table, "metadata", "version-hint.text"), encoding="utf-8").read().strip()
        t = StaticTable.from_metadata("file://" + os.path.join(table, "metadata", f"v{hint}.metadata.json")).scan(selected_fields=tuple(wanted)).to_arrow()
    rows = [[plain(r[c]) for c in wanted] for r in t.to_pylist()]
    return sorted(rows, key=lambda r: (r[0], r[1]))


if __name__ == "__main__":
    try:
        sys.stdout.write(json.dumps({"rows": read(sys.argv[1], sys.argv[2], sys.argv[3:])}) + "\n")
        sys.stdout.flush()
        os._exit(0)
    except Exception as e:  # noqa: BLE001 - the runner reports the words
        sys.stderr.write(f"{type(e).__name__}: {e}\n")
        sys.stderr.flush()
        os._exit(1)
