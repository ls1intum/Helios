# shellcheck shell=bash
# Shared functions of the Helios Runner setup scripts (helios-runner-setup-vm,
# helios-runner-add-project, helios-runner-add-environment). Sourced, not run.
#
# HELIOS_RUNNER_ROOT (default empty) prefixes every file path the scripts read
# or write; the tests set it to a temporary directory and put stubs for the
# system commands (apt-get, useradd, systemctl, ...) first on PATH. Paths
# written into files (config.yaml, the systemd unit) never carry the prefix.

R="${HELIOS_RUNNER_ROOT:-}"
R="${R%/}"
DRY_RUN=0

VENV=/opt/helios-agent/venv
AGENT_BIN=/usr/local/bin/helios-agent
CONFIG_ROOT=/etc/helios-agent
UNIT_FILE=/etc/systemd/system/helios-agent@.service
SBIN=/usr/local/sbin

# The same rules as the agent (internal/config) and the in-app guides.
PROJECT_RE='^[a-z0-9]{1,19}$'
REPOSITORY_RE='^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$'
BRANCH_RE='^[A-Za-z0-9._/-]+$'
HOST_RE='^[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$'
SSH_USER_RE='^[A-Za-z_][A-Za-z0-9_.-]{0,31}$'
GROUP_RE='^[A-Za-z0-9_][A-Za-z0-9_-]*$'
INVENTORY_RE='^[A-Za-z0-9._][A-Za-z0-9._/-]*$'
TIMEOUT_RE='^([0-9]+(h|m|s))+$'
TOKEN_RE='^[A-Za-z0-9._~+/=-]+$'

die() {
	printf 'error: %s\n' "$*" >&2
	exit 1
}

note() {
	printf '%s\n' "$*"
}

# need_value <option> <argc>: an option that takes a value must have one.
need_value() {
	[ "$2" -ge 2 ] || die "$1 needs a value (see --help)"
}

require_root() {
	[ "$(id -u)" = 0 ] || die "run this script as root, for example with sudo"
}

# run <command...>: prints the command and runs it, or only prints it with --dry-run.
run() {
	if [ "$DRY_RUN" = 1 ]; then
		printf '[dry-run] %s\n' "$(quote_cmd "$@")"
	else
		printf '+ %s\n' "$(quote_cmd "$@")"
		"$@"
	fi
}

quote_cmd() {
	local out="" arg
	for arg in "$@"; do
		out="$out $(printf '%q' "$arg")"
	done
	printf '%s' "${out# }"
}

# write_file <mode> <owner:group> <path> [secret]: writes stdin atomically to
# path. With --dry-run it prints the content instead (never for secret files).
write_file() {
	local mode="$1" owner="$2" path="$3" secret="${4:-}" tmp
	if [ "$DRY_RUN" = 1 ]; then
		printf '[dry-run] write %s (mode %s, %s)\n' "$path" "$mode" "$owner"
		if [ -z "$secret" ]; then
			sed 's/^/    | /'
		else
			cat >/dev/null
		fi
		return 0
	fi
	printf '+ write %s (mode %s, %s)\n' "$path" "$mode" "$owner"
	tmp="$(mktemp "$(dirname "$path")/.helios-runner.XXXXXX")"
	if ! { chmod "$mode" "$tmp" && cat >"$tmp" && chown "$owner" "$tmp" && mv -f "$tmp" "$path"; }; then
		rm -f "$tmp"
		die "could not write $path"
	fi
}

# matches <value> <regex>
matches() {
	[[ "$1" =~ $2 ]]
}

validate_project() {
	matches "$1" "$PROJECT_RE" ||
		die "invalid project '$1': use 1 to 19 lower-case letters and digits (the user helios-agent-<project> is limited to 32 characters)"
}

validate_repository() {
	local owner name
	matches "$1" "$REPOSITORY_RE" || die "invalid repository '$1': use the GitHub form owner/name"
	owner="${1%%/*}"
	name="${1#*/}"
	case "$owner" in . | ..) die "invalid repository '$1': owner must not be . or .." ;; esac
	case "$name" in . | ..) die "invalid repository '$1': name must not be . or .." ;; esac
}

validate_branch() {
	if ! matches "$1" "$BRANCH_RE" || [[ "$1" == *..* ]] || [[ "$1" == -* ]] || [[ "$1" == /* ]]; then
		die "invalid branch '$1': use letters, digits and . _ / - (no '..', not starting with - or /)"
	fi
}

validate_project_exists() {
	[ -f "$R$CONFIG_ROOT/$1/config.yaml" ] ||
		die "project '$1' has no Helios Runner on this VM ($CONFIG_ROOT/$1/config.yaml is missing); run helios-runner-add-project first"
}

agent_user() { printf 'helios-agent-%s' "$1"; }
agent_home() { printf '/var/lib/helios-agent-%s' "$1"; }
unit_name() { printf 'helios-agent@%s' "$1"; }

# as_user <user> <home> <command...>: runs a command as the project's user with its HOME.
as_user() {
	local user="$1" home="$2"
	shift 2
	run runuser -u "$user" -- env HOME="$home" "$@"
}
