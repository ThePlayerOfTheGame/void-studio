# shellcheck shell=bash
# Opt-in-by-PanVK Wine `err+seh` diagnostics for the Studio process.
#
# Source this file, then invoke:
#   panvk_run_wine COMMAND [ARG ...]
# (for example: LD_PRELOAD="$panvk_boot" panvk_run_wine "$WINE" RobloxStudioBeta.exe)
#
# The function runs the original command with exactly the supplied argv, keeps
# stdout/stderr and the command's exit status, and only enables diagnostics
# when SD_PANVK_ACTIVE=1.  When active:
#   - WINEDEBUG is set to `err+seh` for Wine only;
#   - an existing LD_PRELOAD is preserved for Wine only, not for the helper;
#   - Wine stderr is streamed unchanged to the original stderr;
#   - Wine stdout is not captured or altered;
#   - only a bounded, allowlisted snapshot is written to
#     ${VOID_PANVK_SEH_PATH:-/root/.studio-droid-panvk-seh} (reset at launch).

panvk_run_wine() {
    if [ "${SD_PANVK_ACTIVE:-0}" != 1 ]; then
        "$@"
        return $?
    fi
    if [ "$#" -eq 0 ]; then
        return 2
    fi

    local src=${BASH_SOURCE[0]:-}
    local helper_dir=
    case "$src" in
        */*)
            helper_dir=${src%/*}
            [ -n "$helper_dir" ] || helper_dir=/
            ;;
        *)
            helper_dir=.
            ;;
    esac
    # Resolve with shell builtins only so LD_PRELOAD does not leak into a
    # dirname/pwd helper process before we sanitize the environment.
    helper_dir=$(cd -- "$helper_dir" 2>/dev/null && pwd -P) || helper_dir=
    local helper="${helper_dir:+$helper_dir/}panvk-seh.py"
    if [ -z "$helper_dir" ] || [ ! -r "$helper" ] || ! command -v python3 >/dev/null 2>&1; then
        "$@"
        return $?
    fi

    local seh_file=${VOID_PANVK_SEH_PATH:-/root/.studio-droid-panvk-seh}
    local preload_present=0
    local preload=
    if [ "${LD_PRELOAD+x}" = x ]; then
        preload_present=1
        preload=$LD_PRELOAD
    fi

    local rc=0
    (
        unset LD_PRELOAD
        VOID_PANVK_SEH_PATH="$seh_file" \
        VOID_PANVK_SEH_PRELOAD_PRESENT="$preload_present" \
        VOID_PANVK_SEH_LD_PRELOAD="$preload" \
        python3 -I "$helper" run -- "$@"
    ) || rc=$?
    return "$rc"
}
