"""Host-local outputs shared with Java LocalDataPaths. Never create directories on import."""
import os
from pathlib import Path

SOURCE = Path(__file__).resolve().parents[1]


def data_root():
    override = os.environ.get("DATA_AGENT_DATA_ROOT", "")
    base = next((os.environ[key] for key in ("LOCALAPPDATA", "XDG_DATA_HOME")
                 if os.environ.get(key, "").strip()), Path.home() / ".local/share")
    root = Path(override) if override.strip() else Path(base) / "DataAgentProMax"
    if not root.is_absolute():
        raise ValueError("DATA_AGENT_DATA_ROOT must be absolute")
    root = root.resolve()
    if any((parent / ".git").exists() for parent in (root, *root.parents)):
        raise ValueError("Local data directory must be outside Git")
    return root


def dataset_output(name):
    # 仅映射仓库内置档位，保留用户定制的配置。
    if name in ("out", "out/s2-small", "out/s2-medium", "out/s2-large", "out/s2-report", "out/isolated_m0"):
        return data_root() / "dataset-gen" / name
    return Path(name)


def existing(current, legacy):
    # 旧路径仅读取。显式隔离时不得混读旧数据。
    if not os.environ.get("DATA_AGENT_DATA_ROOT", "").strip() and not current.exists() and legacy.exists():
        return legacy
    return current


def metadata(tier):
    return existing(dataset_output("out/" + tier), SOURCE / "out" / tier)
