#!/usr/bin/env bash
# Runs a command with a loopback interface of its own, as the current user and with the current
# environment, so that a host and a guest game can run on one machine without sharing
# 127.0.0.1: the guest's helper can then bind the same loopback UDP port numbers that the
# host's voice mod holds. For tests only.
#   scripts/netns-run.sh ./gradlew --no-daemon :versions:1.21.1:neoforge:runSmoke
#
# Only the network is separate. The command still runs as the calling user with that user's
# files, environment and working directory, as it would without this script, so run only
# commands you trust: this is not a sandbox.
#
# It needs no privileges and changes nothing on the machine. pasta (from the passt package)
# puts the command in a user and network namespace of its own and carries its traffic to the
# internet from an ordinary process, so there is no sudo, no firewall rule, no forwarding
# setting and no interface or namespace with a name that could outlive the run or collide
# with another. The namespaces end with the processes in them.
# Needs Linux with unprivileged user namespaces, pasta, util-linux (unshare, setpriv, mount),
# procps (pgrep) and GNU coreutils 8.31 or later (env --default-signal).
# scripts/netns-run-test.sh checks the behaviour described here.
#
# Two Gradle processes in different namespaces cannot share a Gradle user home (they negotiate
# its locks over loopback), so give the one in the namespace its own GRADLE_USER_HOME.
set -euo pipefail

fail() {
  echo "netns-run: $*" >&2
  exit 1
}

# signal_mask prints one of the signal masks a command started from here would begin with,
# in hexadecimal: SigIgn for the signals it ignores, SigBlk for the ones it has blocked. It
# is read from a command rather than from this shell, which ignores some signals for its
# own purposes.
signal_mask() {
  sed -n "s/^$1:[[:space:]]*//p" /proc/self/status
}

# How long a command that was told to end may take, in tenths of a second. Past that, its
# process namespace is ended, which nothing in it can ignore.
grace=100

# ---- Inside the namespaces ---------------------------------------------------------------
# pasta starts this script again as the first process of the new namespaces, where it is
# root of a user namespace that maps only the calling user. It runs the command as that
# user again and passes on signals and the exit status. As process 1 of its process
# namespace it also guarantees that nothing of the command survives it: when it exits, the
# kernel ends every process still in the namespace.
if [[ ${1:-} == --inside ]]; then
  uid=$2
  gid=$3
  ignored_outside=$4
  blocked_outside=$5
  shift 5

  child=
  stopping=
  forward() {
    stopping=1
    [[ -z $child ]] || kill -s TERM "$child" 2>/dev/null || true
  }
  trap forward HUP INT TERM

  # pasta leaves some signals ignored or blocked that the caller had not (SIGUSR1 blocked,
  # for one, which xvfb-run waits for), and a shell script makes a command it starts in the
  # background ignore SIGINT and SIGQUIT (0x6). Give the command the caller's settings back.
  changed=$((((0x$(signal_mask SigIgn) | 0x6) & ~0x$ignored_outside) | (0x$(signal_mask SigBlk) & ~0x$blocked_outside)))
  restore=
  for signal in {1..31} {34..64}; do
    if (((changed >> (signal - 1)) & 1)); then
      restore+=${restore:+,}$signal
    fi
  done
  run=(unshare --user --map-user="$uid" --map-group="$gid" --)
  [[ -z $restore ]] || run+=(env --default-signal="$restore")

  # A resolver on the machine's own loopback, such as systemd-resolved's, is out of reach
  # from here, so name a public one instead. Both mounts are private to this run's mount
  # namespace: the machine's file is not changed and no file is created on its disks. The
  # replacement lives in a memory file system that is mounted over /tmp only until the
  # replacement is in place.
  if grep -Eq '^nameserver[[:space:]]+(127\.|::1)' /etc/resolv.conf 2>/dev/null; then
    mount -t tmpfs -o mode=755 netns-run /tmp || fail "could not replace the loopback resolver"
    echo "nameserver 1.1.1.1" >/tmp/resolv.conf
    chmod 644 /tmp/resolv.conf
    mount --bind /tmp/resolv.conf /etc/resolv.conf || fail "could not replace the loopback resolver"
    umount /tmp || fail "could not replace the loopback resolver"
  fi

  [[ -z $stopping ]] || exit 143
  # The command runs in the background so that a signal is handled at once rather than
  # after the command ends. It keeps this script's standard input.
  "${run[@]}" "$@" <&0 &
  child=$!
  # A signal that arrived while the command was being started found nothing to end.
  [[ -z $stopping ]] || forward
  set +e
  # wait returns early when a signal arrives.
  while :; do
    wait "$child"
    status=$?
    kill -0 "$child" 2>/dev/null || exit "$status"
    [[ -z $stopping ]] || break
  done
  # The command was told to end. The request is repeated in case the first one reached the
  # command while it was still being started, where it is lost.
  for tick in $(seq "$grace"); do
    sleep 0.1
    if ! kill -0 "$child" 2>/dev/null; then
      wait "$child"
      exit $?
    fi
    ((tick % 10)) || kill -s TERM "$child" 2>/dev/null
  done
  exit 143
fi

# ---- On the machine ----------------------------------------------------------------------
if [[ $# -eq 0 ]]; then
  echo "usage: $0 command [argument...]" >&2
  exit 2
fi
[[ $(uname -s) == Linux ]] || fail "this needs Linux"
command -v pasta >/dev/null ||
  fail "pasta is not installed. Install the passt package (Debian, Ubuntu: sudo apt-get install passt; Fedora: sudo dnf install passt)"
for tool in unshare setpriv mount pgrep; do
  command -v "$tool" >/dev/null || fail "$tool is not installed (packages: util-linux, procps)"
done
env --default-signal=PIPE true 2>/dev/null || fail "env does not know --default-signal (needs GNU coreutils 8.31 or later)"
[[ $(id -u) -ne 0 ]] || fail "run this as an ordinary user, not as root"

script=$(readlink -f "${BASH_SOURCE[0]}")
ignored=$(signal_mask SigIgn)
blocked=$(signal_mask SigBlk)
pasta_pid=
inside=
inside_started=
ready=
signalled=

# A signal ends the command, and through it the run. The loop below passes it on.
on_signal() {
  signalled=$1
  [[ -n $pasta_pid ]] || exit $((128 + $1))
}
trap 'on_signal 1' HUP
trap 'on_signal 2' INT
trap 'on_signal 15' TERM

# started prints when process $1 started, or nothing if it is gone or only waiting to be
# collected. A process id together with its start time names one process for good, so
# checking it before a signal is sent keeps the signal from reaching an unrelated process
# that was given the same id later.
started() {
  awk '$3 != "Z" {print $22}' "/proc/$1/stat" 2>/dev/null
}

# inside_alive says whether the first process inside the namespaces is still running.
inside_alive() {
  [[ -n $inside && -n $inside_started && $(started "$inside") == "$inside_started" ]]
}

# signal_inside sends signal $1 to the first process inside, if it is still running.
signal_inside() {
  inside_alive && kill -s "$1" "$inside" 2>/dev/null
}

# catches_term says whether process $1 has installed a handler for SIGTERM. The first
# process of a process namespace is not sent signals it has no handler for, so a signal
# passed on before then would be lost.
catches_term() {
  local caught
  caught=$(awk '$1 == "SigCgt:" {print $2}' "/proc/$1/status" 2>/dev/null) || return 1
  [[ -n $caught ]] && ((0x$caught & 0x4000))
}

# find_inside looks among pasta's children for the first process inside the namespaces: the
# one that is running this script's inside part and has started listening for signals.
# pasta has short-lived children of its own, and the right one is first pasta's own code,
# then setpriv and only then this script.
find_inside() {
  local pid args
  for pid in $(pgrep -P "$pasta_pid"); do
    args=()
    { mapfile -d '' -n 3 args <"/proc/$pid/cmdline"; } 2>/dev/null || continue
    if [[ ${args[1]:-} == "$script" && ${args[2]:-} == --inside ]] && catches_term "$pid"; then
      inside=$pid
      inside_started=$(started "$pid")
      return 0
    fi
  done
  return 1
}

# Nothing inside leads to the machine's loopback. No port is forwarded in either direction:
# with pasta's defaults, the ports open on the machine's loopback would be bound inside as
# well, which is exactly what this is here to avoid. And the namespace's gateway address is
# only the gateway: by default pasta would deliver what is sent to it to the machine's
# loopback. Outgoing connections work as usual. pasta is told not to look for the machine's
# name servers, which it would only hand out over DHCP; nothing inside asks, and it warns
# when the only one is on the machine's loopback, which the inner stage deals with itself.
# The two parent-death signals cover the ends that cannot be handled here: if this script is
# killed outright, pasta is told to end, and when pasta ends before the command for any
# reason, the command's side is told to end.
setpriv --pdeathsig TERM -- \
  pasta --quiet --config-net --no-map-gw --dns none -t none -u none -T none -U none -- \
  setpriv --pdeathsig TERM -- \
  "$script" --inside "$(id -u)" "$(id -g)" "$ignored" "$blocked" "$@" <&0 &
pasta_pid=$!

set +e
status=
told=0
unready=0
while kill -0 "$pasta_pid" 2>/dev/null; do
  if [[ -z $ready ]]; then
    if find_inside; then
      ready=1
    elif [[ -n $signalled ]] && ((unready > grace)); then
      # Nothing inside got as far as listening for signals, so there is nothing to shut down.
      kill -s TERM "$pasta_pid" 2>/dev/null
      sleep 0.1
    else
      [[ -z $signalled ]] || unready=$((unready + 1))
      sleep 0.05
    fi
  elif [[ -n $signalled ]]; then
    # The command's side is told, not pasta, so that the command keeps its network while it
    # shuts down. It is told again every second, because a signal that arrives while that
    # side is still starting can be lost, and past its grace period the namespace is ended.
    if ((told > grace + 40)); then
      kill -s TERM "$pasta_pid" 2>/dev/null
    elif ((told > grace + 20)); then
      signal_inside KILL
    elif ((told % 10 == 0)); then
      signal_inside TERM
    fi
    told=$((told + 1))
    sleep 0.1
  else
    # wait returns early when a signal arrives, and the loop then comes round again.
    wait "$pasta_pid"
    result=$?
    kill -0 "$pasta_pid" 2>/dev/null || status=$result
  fi
done
[[ -n $status ]] || {
  wait "$pasta_pid"
  status=$?
}

# pasta normally ends after the command. If it ended first, do not return while the command
# is still running: its side has been told to end, and past the grace period its whole
# process namespace is ended.
orphaned=
if inside_alive; then
  orphaned=1
  for _ in $(seq $((grace + 20))); do
    inside_alive || break
    sleep 0.1
  done
  signal_inside KILL
fi
[[ -z $signalled ]] || exit $((128 + signalled))
[[ -z $orphaned ]] || fail "pasta ended before the command did"
exit "$status"
