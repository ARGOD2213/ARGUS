"""
Shared test setup for the Python components (Lambda rule engine and edge agent).

- Puts the repository root on sys.path so ``edge.agent`` imports as a package.
- Points edge agent file paths at a temporary directory before its config is imported.
- Installs minimal in-memory stand-ins for ``boto3`` / ``botocore`` so the code under
  test can be imported and exercised without AWS credentials, network or the SDK.
"""
import importlib.util
import os
import sys
import tempfile
import types
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

_TMP = tempfile.mkdtemp(prefix="argus-tests-")
os.environ.setdefault("LOG_PATH", os.path.join(_TMP, "edge.log"))
os.environ.setdefault("RING_BUFFER_PATH", os.path.join(_TMP, "ring_buffer.db"))
os.environ.setdefault("RULES_PATH", str(REPO_ROOT / "lambda" / "rule_engine" / "config" / "rules.json"))


class ClientError(Exception):
    """Same shape as botocore.exceptions.ClientError for the attributes the code reads."""

    def __init__(self, error_response, operation_name):
        super().__init__(f"{operation_name}: {error_response}")
        self.response = error_response
        self.operation_name = operation_name


def _install_aws_stand_ins() -> None:
    try:
        import boto3  # noqa: F401  pylint: disable=unused-import,import-outside-toplevel
        import botocore.exceptions  # noqa: F401  pylint: disable=unused-import,import-outside-toplevel
        return
    except ImportError:
        pass

    boto3_module = types.ModuleType("boto3")
    boto3_module.client = lambda *args, **kwargs: object()
    botocore_module = types.ModuleType("botocore")
    exceptions_module = types.ModuleType("botocore.exceptions")
    exceptions_module.ClientError = ClientError
    botocore_module.exceptions = exceptions_module
    sys.modules["boto3"] = boto3_module
    sys.modules["botocore"] = botocore_module
    sys.modules["botocore.exceptions"] = exceptions_module


_install_aws_stand_ins()


def client_error(code: str):
    """Build the ClientError class the code under test actually catches."""
    from botocore.exceptions import ClientError as Real  # pylint: disable=import-outside-toplevel
    return Real({"Error": {"Code": code, "Message": code}}, "Operation")


def load_rule_engine():
    """Load lambda/rule_engine/handler.py fresh (``lambda`` is a keyword, so import by path)."""
    path = REPO_ROOT / "lambda" / "rule_engine" / "handler.py"
    spec = importlib.util.spec_from_file_location("argus_rule_engine_handler", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def temp_dir() -> str:
    return tempfile.mkdtemp(dir=_TMP)
