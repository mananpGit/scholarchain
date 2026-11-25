# shellcheck shell=bash
# shellcheck disable=SC2034 # the SC_* globals are read by the scripts that source this file
# scripts/lib/common.sh -- helpers shared by the scripts/*.sh entry points. Owner: infra-engineer.
# Sourced, never executed. Bash 3.2 compatible (macOS default bash).
#
# Provides:
#   sc_init NAME           strict-mode error trap, repository root ($SC_REPO) resolved from the
#                          calling script's own path (never from the current directory), HEAD
#                          ($SC_SHA), and the step markers below.
#   sc_step / sc_ok / sc_fail / sc_die / sc_log
#                          greppable markers:  ==> [STEP] <name>   ==> [OK] <name>
#                                              ==> [FAIL] <name> exit=<N>   ==> [SKIP] <name>
#   sc_timeout SECS CMD... run an external command with a wall-clock limit that ends its whole
#                          process group (see "Timeouts" below).
#   sc_retry N DELAY CMD...  retry a command; ONLY for safe, idempotent, read-only calls.
#                          Retry messages go to stderr.
#   sc_retry_to FILE N DELAY CMD...
#                          as sc_retry, but every attempt writes stdout to a fresh temporary file
#                          that replaces FILE only on success, so a failed attempt's partial
#                          output never reaches FILE.
#   sc_require_clean_tree  refuse a dirty git tree (tracked or untracked, non-ignored files).
#   sc_require_env_dev_staging ENV
#                          dev or staging only. course is refused: course runs go through the
#                          reviewed infra/scripts/ entry points, run by a human directly.
#   sc_data_root DIR       validate and create the evidence root outside the repository.
#   sc_run_logged LOG SECS CMD...
#                          run an external command (a delegated infra script, sbt, ...) from the
#                          repository root with a timeout, tee its output to LOG, set SC_RC.
#
# Exit codes used by every entry point (each script's header lists the ones it uses):
#   0 ok, 2 usage, 3 refused precondition, 4 operation or delegated script failed,
#   5 verification failed, 6 one or more gates failed (check.sh),
#   124 a timed command hit its wall-clock limit (137 if GNU timeout had to send KILL after the
#   30 s grace period). A script passes these through where it passes a delegated code through.
#
# Timeouts. The limit must end the whole process group, not only the direct child, because a
# delegated script starts its own children (aws, terraform, sbt, curl). Two implementations:
#   1. GNU coreutils `timeout` or `gtimeout` (checked with --version): it runs the command in its
#      own process group and signals that group; --kill-after=30 sends KILL if TERM is ignored.
#   2. Otherwise perl (shipped with macOS): the code in SC_PERL_TIMEOUT forks, puts the child in a
#      new process group (setpgrp), execs the command, and on the deadline sends TERM to the
#      negative process group ID, then KILL 30 s later, then exits 124. INT, TERM and HUP received
#      by perl are forwarded to the group, so Ctrl-C still stops the command.
#   With neither available the script refuses (exit 3) instead of running without a limit.
# macOS has no `timeout` by default, so the perl path is the common one there; it needs no extra
# install, which is why it is kept as the fallback rather than requiring coreutils.

SC_EXIT_USAGE=2
SC_EXIT_REFUSED=3
SC_EXIT_FAILED=4
SC_EXIT_VERIFY=5
SC_EXIT_GATES=6

SC_NAME="scripts"
SC_CURRENT_STEP="init"

sc_log() { printf '[%s] %s\n' "$SC_NAME" "$*"; }
sc_step() {
  SC_CURRENT_STEP="$1"
  printf '==> [STEP] %s\n' "$1"
}
sc_ok() { printf '==> [OK] %s\n' "${1:-$SC_CURRENT_STEP}"; }
sc_skip() { printf '==> [SKIP] %s %s\n' "$1" "${2:-}"; }
sc_fail() { printf '==> [FAIL] %s exit=%s\n' "$1" "$2" >&2; }
sc_die() {
  local code="$1"
  shift
  sc_fail "$SC_CURRENT_STEP" "$code"
  printf '[%s] ERROR: %s\n' "$SC_NAME" "$*" >&2
  exit "$code"
}

# Unexpected failures under set -e print a FAIL marker for the current step before exiting.
# Inside a subshell or command substitution (set -E passes the trap down) it prints nothing: the
# parent sees the failure and reports it, often as a guarded `|| sc_die` with a clear message, so
# printing here would add a second, spurious FAIL line.
sc_on_err() {
  if [ "${BASH_SUBSHELL:-0}" -gt 0 ]; then return 0; fi
  local rc="$1" line="$2"
  sc_fail "$SC_CURRENT_STEP" "$rc"
  printf '[%s] ERROR: unexpected failure at line %s (exit %s)\n' "$SC_NAME" "$line" "$rc" >&2
}

# sc_init NAME SCRIPT_PATH
sc_init() {
  SC_NAME="$1"
  local self_dir
  self_dir="$(dirname -- "$2")"
  trap 'sc_on_err $? $LINENO' ERR
  command -v git >/dev/null 2>&1 || sc_die "$SC_EXIT_REFUSED" "git is not installed"
  SC_REPO="$(git -C "$self_dir" rev-parse --show-toplevel 2>/dev/null)" ||
    sc_die "$SC_EXIT_REFUSED" "cannot resolve the repository root from $self_dir"
  [ -f "$SC_REPO/scripts/lib/common.sh" ] && [ -d "$SC_REPO/infra/scripts" ] ||
    sc_die "$SC_EXIT_REFUSED" "$SC_REPO does not look like the ScholarChain repository"
  SC_SHA="$(git -C "$SC_REPO" rev-parse HEAD)"
  export AWS_PAGER=""
}

sc_need() {
  local t
  for t in "$@"; do
    command -v "$t" >/dev/null 2>&1 || sc_die "$SC_EXIT_REFUSED" "$t is not installed"
  done
}

# Perl process-group timeout (see "Timeouts" in the header). Arguments: SECS CMD [ARGS...].
# shellcheck disable=SC2016 # perl code, not a shell expansion
SC_PERL_TIMEOUT='
use strict;
use warnings;
use POSIX ();
my $secs = shift @ARGV;
my $pid = fork();
die "sc_timeout: fork failed: $!\n" unless defined $pid;
if ($pid == 0) {
  setpgrp(0, 0);
  exec { $ARGV[0] } @ARGV;
  print STDERR "sc_timeout: exec failed: $ARGV[0]: $!\n";
  POSIX::_exit(127);
}
setpgrp($pid, $pid);
my $timed_out = 0;
my $stage = 0;
$SIG{ALRM} = sub {
  $timed_out = 1;
  if ($stage == 0) { $stage = 1; kill "TERM", -$pid; alarm 30; }
  else { kill "KILL", -$pid; }
};
for my $name (qw(INT TERM HUP)) {
  my $sig = $name;
  $SIG{$sig} = sub { kill $sig, -$pid; };
}
alarm $secs;
my $w;
do { $w = waitpid($pid, 0); } while ($w == -1 && $!{EINTR});
my $status = $?;
alarm 0;
kill "KILL", -$pid if $timed_out;
exit 124 if $timed_out;
exit 125 if $w == -1;
exit(128 + ($status & 127)) if $status & 127;
exit($status >> 8);
'

sc_is_gnu_timeout() { "$1" --version 2>/dev/null | grep 'GNU coreutils' >/dev/null; }

# sc_timeout_prefix SECS: sets the array SC_TO to a command prefix that runs the rest of the
# command line with a wall-clock limit that ends the whole process group.
sc_timeout_prefix() {
  if command -v timeout >/dev/null 2>&1 && sc_is_gnu_timeout timeout; then
    SC_TO=(timeout --kill-after=30 "$1")
  elif command -v gtimeout >/dev/null 2>&1 && sc_is_gnu_timeout gtimeout; then
    SC_TO=(gtimeout --kill-after=30 "$1")
  elif command -v perl >/dev/null 2>&1; then
    SC_TO=(perl -e "$SC_PERL_TIMEOUT" "$1")
  else
    sc_die "$SC_EXIT_REFUSED" "no timeout implementation: install GNU coreutils (timeout or gtimeout) or perl"
  fi
}

sc_timeout() {
  local secs="$1"
  shift
  sc_timeout_prefix "$secs"
  "${SC_TO[@]}" "$@"
}

sc_retry() {
  local attempts="$1" delay="$2" n=1
  shift 2
  while :; do
    if "$@"; then return 0; fi
    [ "$n" -lt "$attempts" ] || return 1
    sc_log "retry $n/$attempts failed; waiting ${delay}s (read-only call)" >&2
    sleep "$delay"
    n=$((n + 1))
  done
}

# sc_retry_to FILE ATTEMPTS DELAY CMD...: stdout of each attempt goes to a fresh temporary file
# next to FILE; only a successful attempt's file is moved to FILE. Failed output is discarded.
sc_retry_to() {
  local file="$1" attempts="$2" delay="$3" n=1 tmp
  shift 3
  while :; do
    tmp="$(umask 077 && mktemp "$file.attempt.XXXXXX")"
    if "$@" >"$tmp"; then
      mv -f -- "$tmp" "$file"
      return 0
    fi
    rm -f -- "$tmp"
    [ "$n" -lt "$attempts" ] || return 1
    sc_log "retry $n/$attempts failed; waiting ${delay}s (read-only call)" >&2
    sleep "$delay"
    n=$((n + 1))
  done
}

# --untracked-files=normal overrides a repository's status.showUntrackedFiles=no, so untracked
# files always count. A failing git status refuses (exit 3) instead of reading as "clean".
sc_is_dirty() {
  local out
  out="$(git -C "$SC_REPO" status --porcelain --untracked-files=normal)" ||
    sc_die "$SC_EXIT_REFUSED" "git status failed; cannot tell whether the tree is clean"
  [ -n "$out" ]
}

sc_require_clean_tree() {
  if sc_is_dirty; then
    git -C "$SC_REPO" status --short >&2
    sc_die "$SC_EXIT_REFUSED" "the git tree is dirty; commit or remove the changes first (evidence must name a commit)"
  fi
}

sc_require_env_dev_staging() {
  case "$1" in
    dev|staging) ;;
    course) sc_die "$SC_EXIT_REFUSED" "--env course is refused here; a human runs the course environment through the reviewed infra/scripts/ entry point directly" ;;
    *) sc_die "$SC_EXIT_USAGE" "--env must be dev or staging" ;;
  esac
}

# sc_canon_dir DIR: physical absolute path of an existing directory.
sc_canon_dir() { (CDPATH='' cd -P -- "$1" && pwd -P); }

# sc_data_root DIR: create (mode 700) and validate an evidence root; prints its physical path.
# Refuses a relative path and any path inside the repository.
sc_data_root() {
  local d="$1" canon repo
  case "$d" in
    /*) ;;
    *) sc_die "$SC_EXIT_USAGE" "the data root must be an absolute path (got '$d')" ;;
  esac
  (umask 077 && mkdir -p -- "$d") || sc_die "$SC_EXIT_REFUSED" "cannot create $d"
  canon="$(sc_canon_dir "$d")" || sc_die "$SC_EXIT_REFUSED" "cannot resolve $d"
  repo="$(sc_canon_dir "$SC_REPO")"
  case "$canon/" in
    "$repo"/*) sc_die "$SC_EXIT_REFUSED" "the data root $canon is inside the repository; evidence is written outside it" ;;
  esac
  printf '%s\n' "$canon"
}

sc_mkdir_private() { (umask 077 && mkdir -p -- "$1"); }

sc_utc_now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
sc_stamp() { date -u +%Y%m%dT%H%M%SZ; }

# sc_sha256 FILE: lowercase hex sha256 of a file.
sc_sha256() { shasum -a 256 -- "$1" | awk '{print $1}'; }

# sc_run_logged LOG TIMEOUT CMD...: run the external command CMD with the repository root as
# its working directory (in a subshell, so the caller's directory never changes; delegated
# infra scripts resolve the repository with `git rev-parse --show-toplevel`, which depends on
# the working directory) and a wall-clock limit. Shows its full output, appends it to LOG, and
# sets SC_RC to CMD's exit code (pipefail: tee succeeds, so the pipeline status is CMD's).
# Always returns 0; callers read SC_RC.
sc_run_logged() {
  local log="$1" secs="$2"
  shift 2
  sc_timeout_prefix "$secs"
  if (CDPATH='' cd -P -- "$SC_REPO" && exec "${SC_TO[@]}" "$@") 2>&1 | tee -a "$log"; then
    SC_RC=0
  else
    SC_RC=$?
  fi
  return 0
}
