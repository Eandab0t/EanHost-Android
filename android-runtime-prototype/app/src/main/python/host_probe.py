"""Bounded, bundled CPython workload. No downloads or user code execution."""
import json
import platform
import sqlite3
import ssl
import sys
import time
from contextlib import closing
from pathlib import Path


def tick(data_dir):
    """Commit a durable counter and return observed interpreter capabilities."""
    root = Path(data_dir)
    root.mkdir(parents=True, exist_ok=True)
    with closing(sqlite3.connect(root / "probe.sqlite3", timeout=2)) as db:
        with db:
            db.execute("CREATE TABLE IF NOT EXISTS probe (id INTEGER PRIMARY KEY, ticks INTEGER NOT NULL)")
            db.execute("INSERT OR IGNORE INTO probe VALUES (1, 0)")
            db.execute("UPDATE probe SET ticks = ticks + 1 WHERE id = 1")
            count = db.execute("SELECT ticks FROM probe WHERE id = 1").fetchone()[0]
    return json.dumps({
        "implementation": platform.python_implementation(),
        "python": platform.python_version(),
        "architecture": platform.machine(),
        "sqlite": sqlite3.sqlite_version,
        "openssl": ssl.OPENSSL_VERSION,
        "bits": 64 if sys.maxsize > 2**32 else 32,
        "ticks": count,
        "time_unix": time.time(),
    }, sort_keys=True)
