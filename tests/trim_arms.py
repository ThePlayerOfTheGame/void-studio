"""Reading studio.sh's trim_mobile_plugins case arms (which built-in plugins mobile mode keeps)."""
import re


def trim_arm(script, plugin):
    """The case arm that names PLUGIN: from its first pattern line to its ";;"."""
    at = script.index(plugin + '|') if plugin + '|' in script else script.index(plugin + ')')
    end = script.index(';;', at) + 2
    start = script.rindex('\n', 0, at) + 1
    # Back to the arm's first line (pattern lines continued with a backslash).
    while start > 1 and script[:start - 1].rstrip().endswith('\\'):
        start = script.rindex('\n', 0, start - 1) + 1
    return script[start:end]


def kept_by_default(arm):
    """An arm that keeps its plugins: "continue" outright, or unless a memory option is on (plugin trimming,
    or the memory saver's ultra trim)."""
    body = arm[arm.index(')') + 1:]
    return bool(re.fullmatch(r'\s*(\[ "\$(trim_opt|ultra_trim)" = 1 \] \|\| )?continue ;;', body))
