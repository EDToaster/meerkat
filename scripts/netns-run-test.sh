#!/usr/bin/env bash
# Checks what scripts/netns-run.sh promises: the command runs as the caller with a loopback
# of its own and a way out to the internet, its exit status, input and signal settings pass
# through, a signal or the loss of any part of the run ends everything, and the machine is
# left as it was found. Needs what netns-run.sh needs, plus python3 for the port checks and
# a network connection, so it is run by hand, not in CI. It uses no privileges either.
#   scripts/netns-run-test.sh
set -euo pipefail
cd "$(dirname "$0")/.."
run=$(readlink -f scripts/netns-run.sh)
me=$(id -u)
failures=0

work=$(mktemp -d)
# cleanup ends whatever this test still has running and removes its files. Every step is
# attempted, whatever the earlier ones did.
cleanup() {
  set +e
  trap '' HUP INT TERM
  local pids
  pids=$(jobs -p)
  [[ -z $pids ]] || kill $pids 2>/dev/null
  wait 2>/dev/null
  rm -rf "$work"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

# state prints what a leaked run would leave behind: named network namespaces, interfaces,
# addresses, routes, the forwarding setting, processes of a run, and files of pasta's.
# Firewall rules cannot be read without privileges; the script has none to change them.
state() {
  echo "forwarding: $(cat /proc/sys/net/ipv4/ip_forward)"
  echo "namespaces: $(ls /run/netns 2>/dev/null | sort | tr '\n' ' ')"
  echo "links: $(ls /sys/class/net | sort | tr '\n' ' ')"
  echo "addresses: $(hostname -I)"
  echo "routes:"
  sort /proc/net/route
  echo "pasta processes: $(pgrep -u "$me" -c -f '^pasta --quiet --config-net' || true)"
  echo "inside processes: $(pgrep -u "$me" -c -f -- "$run --inside" || true)"
  echo "files:"
  find /tmp "/run/user/$me" /dev/shm -maxdepth 1 \
    \( -name '*pasta*' -o -name '*passt*' -o -name 'netns-run*' \) 2>/dev/null | sort || true
}

check() {
  if "${@:2}"; then
    echo "ok    $1"
  else
    echo "FAIL  $1"
    failures=$((failures + 1))
  fi
}

# same says whether the machine is in the given state now.
same() { [[ $1 == "$(state)" ]]; }

# unchanged says whether the machine is in the given earlier state, allowing a few seconds
# for processes that are on their way out, and shows the difference if it is not.
unchanged() {
  settles 5 same "$1" && return 0
  diff <(echo "$1") <(state) >&2
  return 1
}

# silent runs a command without its standard output.
silent() { "$@" >/dev/null; }

# gone says whether no process with exactly the given command line is left.
gone() { ! pgrep -u "$me" -f "^$1\$" >/dev/null; }

# settles waits up to the given number of seconds for the condition to hold.
settles() {
  local seconds=$1
  shift
  for _ in $(seq $((seconds * 10))); do
    if "$@"; then return 0; fi
    sleep 0.1
  done
  "$@"
}

# status_of runs a command and prints its exit status.
status_of() {
  local status=0
  "$@" >/dev/null 2>&1 || status=$?
  echo "$status"
}

# signalled starts the wrapper around a sleep with the given unique duration, sends the
# wrapper a signal after a delay, and says whether it then exits with the expected status
# within the time limit, leaving neither the sleep nor a pasta process of the run behind.
# The wrapper is started with SIGINT at its default, which a background job of a script
# would otherwise ignore.
signalled() {
  local signal=$1 delay=$2 duration=$3 expected=$4 limit=$5 pid status=0 started
  env --default-signal=INT "$run" sleep "$duration" &
  pid=$!
  sleep "$delay"
  started=$SECONDS
  kill -s "$signal" "$pid"
  wait "$pid" || status=$?
  [[ $status -eq $expected ]] || { echo "status $status, expected $expected" >&2; return 1; }
  ((SECONDS - started <= limit)) || { echo "took $((SECONDS - started)) s" >&2; return 1; }
  gone "sleep $duration" || { echo "the command is still running" >&2; return 1; }
}

before=$(state)

# ---- What the command sees ---------------------------------------------------------------
check "runs as the caller, in the caller's directory, with the caller's environment" \
  test "$(MCLINK_NETNS_TEST=kept "$run" sh -c 'echo "$(id -u):$(id -g) $HOME $PWD $MCLINK_NETNS_TEST"')" \
  = "$me:$(id -g) $HOME $PWD kept"
check "passes on a zero exit status" test "$(status_of "$run" true)" -eq 0
check "passes on a non-zero exit status" test "$(status_of "$run" sh -c 'exit 7')" -eq 7
check "passes on standard input" test "$(echo through | "$run" cat)" = through
check "leaves the signal settings as the caller has them" \
  test "$("$run" grep -E '^Sig(Ign|Blk):' /proc/self/status)" = "$(grep -E '^Sig(Ign|Blk):' /proc/self/status)"
check "keeps a signal the caller ignores ignored" \
  test "$(trap '' HUP; "$run" grep '^SigIgn:' /proc/self/status)" = "$(trap '' HUP; grep '^SigIgn:' /proc/self/status)"
check "gives the command a network namespace of its own" \
  test "$("$run" readlink /proc/self/ns/net)" != "$(readlink /proc/self/ns/net)"
check "reaches the internet by address" \
  "$run" timeout 15 bash -c 'exec 3<>/dev/tcp/1.1.1.1/443'
check "resolves names" silent "$run" timeout 15 getent hosts github.com

# A UDP port held on every address and a TCP port listening on loopback, both on the
# machine. Inside, the first must be free and the second must not answer.
port=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
python3 - "$port" <<'EOF' &
import socket, sys, time
port = int(sys.argv[1])
udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
udp.bind(("0.0.0.0", port))
tcp = socket.socket()
tcp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
tcp.bind(("127.0.0.1", port))
tcp.listen()
time.sleep(600)
EOF
holder=$!
bind_udp='import socket, sys; socket.socket(socket.AF_INET, socket.SOCK_DGRAM).bind(("127.0.0.1", int(sys.argv[1])))'
connect_tcp='import socket, sys; socket.create_connection(("127.0.0.1", int(sys.argv[1])), 3)'
settles 5 python3 -c "$connect_tcp" "$port" 2>/dev/null
check "the port is taken on the machine" test "$(status_of python3 -c "$bind_udp" "$port")" -ne 0
check "a UDP port held on the machine is free on the loopback inside" \
  "$run" python3 -c "$bind_udp" "$port"
check "a loopback listener on the machine is not reachable inside" \
  test "$(status_of "$run" python3 -c "$connect_tcp" "$port")" -ne 0
# pasta can also make the namespace's default gateway stand for the machine's loopback.
# The address is read from the namespace's routing table, where it is stored in hexadecimal
# with the last byte first.
connect_gateway='
import socket, struct, sys
gateway = None
for line in open("/proc/net/route").read().splitlines()[1:]:
    fields = line.split()
    if fields[1] == "00000000" and int(fields[3], 16) & 2:
        gateway = socket.inet_ntoa(struct.pack("<L", int(fields[2], 16)))
if gateway is None:
    sys.exit(3)
try:
    socket.create_connection((gateway, int(sys.argv[1])), 3)
except OSError:
    sys.exit(1)
'
check "the namespace's gateway address does not lead to the machine's loopback" \
  test "$(status_of "$run" python3 -c "$connect_gateway" "$port")" -eq 1
kill "$holder"
wait "$holder" 2>/dev/null || true

# ---- A resolver on the machine's loopback --------------------------------------------------
# Seen from a mount namespace in which /etc/resolv.conf names a loopback resolver, as on a
# machine with systemd-resolved. The file is replaced for the command only, and the memory
# file system used for that is gone from /tmp again by the time the command runs.
echo "nameserver 127.0.0.53" >"$work/resolv.conf"
chmod 644 "$work/resolv.conf"
touch "$work/marker"
with_loopback_resolver() {
  unshare --user --map-root-user --mount bash -c '
    mount --bind "$1" /etc/resolv.conf &&
    exec unshare --user --map-user="$2" --map-group="$3" -- "${@:4}"' bash \
    "$work/resolv.conf" "$me" "$(id -g)" "$@"
}
check "replaces a loopback resolver for the command" \
  test "$(with_loopback_resolver "$run" cat /etc/resolv.conf)" = "nameserver 1.1.1.1"
check "resolves names when the machine's resolver is on loopback" \
  silent with_loopback_resolver "$run" timeout 15 getent hosts github.com
check "leaves the caller's resolver file alone" \
  test "$(with_loopback_resolver sh -c "'$run' true && cat /etc/resolv.conf")" = "nameserver 127.0.0.53"
check "the command sees the machine's /tmp" \
  with_loopback_resolver "$run" test -e "$work/marker"

# ---- Ending a run --------------------------------------------------------------------------
check "SIGTERM ends the command, status 143" signalled TERM 1 3601.1 143 3
check "SIGHUP ends the command, status 129" signalled HUP 1 3601.2 129 3
check "SIGINT ends the command, status 130" signalled INT 1 3601.3 130 3
early() {
  local delay
  for delay in 0 0.005 0.01 0.02 0.03 0.04 0.05 0.07 0.1 0.15 0.2 0.3; do
    signalled TERM "$delay" 3601.4 143 8 || { echo "with a delay of $delay s" >&2; return 1; }
  done
}
check "SIGTERM at any moment while the run starts ends it" early

stubborn() {
  local pid status=0 started
  "$run" sh -c 'trap "" TERM; sleep 3601.5' &
  pid=$!
  sleep 1
  started=$SECONDS
  kill -s TERM "$pid"
  wait "$pid" || status=$?
  [[ $status -eq 143 ]] || { echo "status $status" >&2; return 1; }
  ((SECONDS - started <= 15)) || { echo "took $((SECONDS - started)) s" >&2; return 1; }
  gone "sleep 3601.5"
}
check "a command that ignores SIGTERM is ended after the grace period" stubborn

descendants() {
  local pid
  "$run" sh -c 'sleep 3601.6 & (sleep 3601.6 &) ; wait' &
  pid=$!
  settles 5 silent pgrep -u "$me" -f '^sleep 3601.6$' || return 1
  kill -s TERM "$pid"
  wait "$pid" || true
  gone "sleep 3601.6"
}
check "ending the command ends what it started, detached or not" descendants

pasta_lost() {
  local pid status=0 pasta
  "$run" sleep 3601.7 2>/dev/null &
  pid=$!
  settles 5 silent pgrep -u "$me" -f '^sleep 3601.7$' || return 1
  pasta=$(pgrep -u "$me" -P "$pid" -f '^pasta ') || return 1
  kill -s TERM "$pasta"
  wait "$pid" || status=$?
  [[ $status -ne 0 ]] || { echo "status 0" >&2; return 1; }
  gone "sleep 3601.7"
}
check "pasta ending first fails the run and ends the command" pasta_lost

wrapper_killed() {
  local pid
  "$run" sleep 3601.8 &
  pid=$!
  settles 5 silent pgrep -u "$me" -f '^sleep 3601.8$' || return 1
  kill -s KILL "$pid"
  wait "$pid" 2>/dev/null || true
  settles 15 gone "sleep 3601.8"
}
check "killing the wrapper outright still ends the command" wrapper_killed

together() {
  local pids=() pid i
  for i in 1 2 3 4 5; do
    "$run" sh -c 'readlink /proc/self/ns/net; sleep 1' >"$work/together.$i" &
    pids+=($!)
  done
  for pid in "${pids[@]}"; do
    wait "$pid" || return 1
  done
  [[ $(cat "$work"/together.* | sort -u | wc -l) -eq 5 ]]
}
check "several runs at once each get a namespace of their own" together

# ---- Refusals ------------------------------------------------------------------------------
check "refuses to run without a command" test "$(status_of "$run")" -eq 2
check "refuses to run as root" \
  test "$(status_of unshare --user --map-root-user "$run" true)" -eq 1
# A PATH with what the script needs except pasta.
mkdir "$work/bin"
for tool in bash env uname id readlink sed awk grep unshare setpriv mount pgrep true; do
  ln -s "$(type -P "$tool")" "$work/bin/$tool"
done
check "names the package to install when pasta is missing" \
  grep -q "Install the passt package" <(PATH="$work/bin" "$run" true 2>&1 || true)

check "the machine is as it was before" unchanged "$before"

if [[ $failures -ne 0 ]]; then
  echo "$failures check(s) failed"
  exit 1
fi
echo "all checks passed"
