#!/bin/sh
set -eu

if [ "$(uname -m)" != x86_64 ]; then
    echo 'Dieses Setup benötigt Linux x64.' >&2
    exit 1
fi
source_dir=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
if command -v python3 >/dev/null 2>&1 &&
    python3 -I -c 'import ssl, sys; sys.exit(sys.version_info < (3, 10))' >/dev/null 2>&1; then
    exec python3 -I -B "$source_dir/bootstrap.py" "$@"
fi

case ${XDG_DATA_HOME:-} in
    /*) root=$XDG_DATA_HOME/mdua ;;
    *) root=$HOME/.local/share/mdua ;;
esac
root_argument=false
for argument do
    if [ "$root_argument" = true ]; then
        root=$argument
        root_argument=false
    else
        case $argument in
            -root|--root) root_argument=true ;;
            -root=*|--root=*) root=${argument#*=} ;;
        esac
    fi
done

cache=$root/bootstrap-runtime
runtime=$cache/python-3.14.11-20261208
python=$runtime/bin/python3
if [ ! -x "$python" ]; then
    mkdir -p -- "$cache"
    temporary=$(mktemp -d -- "$cache/.python-XXXXXXXX")
    trap 'rm -rf -- "$temporary"' EXIT
    archive=$temporary/python.tar.gz
    url=https://github.com/astral-sh/python-build-standalone/releases/download/20261208/cpython-3.14.11%2B20261208-x86_64-unknown-linux-gnu-install_only_stripped.tar.gz
    digest=93d340a59969c47302e6f8e2a4fd8014d01f83996062dc3c3881a6f57ed86d3e
    if command -v curl >/dev/null 2>&1; then
        curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --max-time 180 --output "$archive" "$url"
    elif command -v wget >/dev/null 2>&1; then
        wget --quiet --https-only --timeout=30 --tries=2 --output-document="$archive" "$url"
    else
        echo 'Für den automatischen Python-Download wird curl oder wget benötigt.' >&2
        exit 1
    fi
    (cd -- "$temporary" && printf '%s  python.tar.gz\n' "$digest" | sha256sum --check --status) || {
        echo 'Die SHA-256-Prüfsumme der Python-Laufzeit stimmt nicht.' >&2
        exit 1
    }
    tar -xzf "$archive" -C "$temporary"
    if [ ! -x "$temporary/python/bin/python3" ]; then
        echo 'Die Python-Distribution ist unvollständig.' >&2
        exit 1
    fi
    mv -T -- "$temporary/python" "$runtime" 2>/dev/null || test -x "$python"
    rm -rf -- "$temporary"
    trap - EXIT
fi
exec "$python" -I -B "$source_dir/bootstrap.py" "$@"
