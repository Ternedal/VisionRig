from __future__ import annotations

import argparse
import sys
from collections.abc import Sequence

import uvicorn

from .api import create_app
from .service_config import ServiceConfig

HOST = "127.0.0.1"
PORT = 8110

# Every variable the core service reads (ServiceConfig, plus VISIONRIG_GIT_SHA in
# api.py). tests/test_cli_main.py fails if this list and those files drift apart.
SERVICE_ENV_VARS: tuple[str, ...] = (
    "VISIONRIG_DEPTH_MANIFEST",
    "VISIONRIG_EMBEDDING_MANIFEST",
    "VISIONRIG_FORCE_CPU",
    "VISIONRIG_GIT_SHA",
    "VISIONRIG_LANDMARKS",
    "VISIONRIG_MAX_SENSOR_FRAME_BYTES",
    "VISIONRIG_MODELRIG_BRIDGE",
    "VISIONRIG_MODELRIG_WORKER_URL",
    "VISIONRIG_MRVISION_KEY_FILE",
    "VISIONRIG_MRVISION_PROFILE",
    "VISIONRIG_OCR",
    "VISIONRIG_RECOGNITION_THRESHOLD",
    "VISIONRIG_SENSOR_CHANGE_JOURNAL_FILE",
    "VISIONRIG_SENSOR_REGISTRY_FILE",
    "VISIONRIG_SPATIAL_RELATIONS",
    "VISIONRIG_YOLO_MANIFEST",
)


def _parser() -> argparse.ArgumentParser:
    return argparse.ArgumentParser(
        prog="visionrig",
        description=(
            f"Run the VisionRig core service on {HOST}:{PORT} (loopback only). "
            "It takes no options: configuration comes from environment variables."
        ),
        epilog=(
            "environment variables:\n  "
            + "\n  ".join(SERVICE_ENV_VARS)
            + "\n\nSee README.md (Quick start) and docs/SENSOR_INGRESS.md."
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )


def main(argv: Sequence[str] | None = None) -> None:
    # Parse first: --help exits 0 and an unknown argument exits 2, both before
    # any configuration is loaded or a port is opened (issue #200).
    _parser().parse_args(sys.argv[1:] if argv is None else argv)
    config = ServiceConfig.from_env()
    bundle = config.build_bundle()
    modelrig_publisher = config.build_modelrig_publisher()
    sensor_registry = config.build_sensor_registry()
    sensor_change_journal = config.build_sensor_change_journal()
    app = create_app(
        bundle.pipeline,
        max_sensor_frame_bytes=config.max_sensor_frame_bytes,
        modelrig_publisher=modelrig_publisher,
        sensor_registry=sensor_registry,
        sensor_change_journal=sensor_change_journal,
    )
    uvicorn.run(app, host=HOST, port=PORT, reload=False)


if __name__ == "__main__":
    main()
