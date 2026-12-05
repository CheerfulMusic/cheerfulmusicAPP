#!/bin/sh
# Scope proof precedes the only controller write, within this new distro's root.
set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
test "$#" = 2
RUN=$1
NSENTER_SHA=$2
printf '%s\n' "$RUN" | grep -Eq '^r[0-9a-f]{12}$'
printf '%s\n' "$NSENTER_SHA" | grep -Eq '^[0-9a-f]{64}$'
test "$RUN" != rb976ef9a43de
test "$(cat /opt/qf-ha/owner.id)" = "$RUN"
test "$(sha256sum /opt/qf-ha/nsenter | cut -d ' ' -f1)" = "$NSENTER_SHA"
NS=/opt/qf-ha/nsenter
full=$($NS -t 1 --cgroup -- cat /proc/self/cgroup | sed -n 's/^0:://p')
root=$($NS -t 1 --cgroup -- awk '$5=="/sys/fs/cgroup" && / - cgroup2 / {print $4}' /proc/self/mountinfo)
printf '%s\n' "$root" | grep -Eq '^/wsl-user/distro-[1-9][0-9]*$'
test "$full" = "$root/non-systemd"
test "$(readlink /proc/self/ns/cgroup)" != "$(readlink /proc/1/ns/cgroup)"
test "$(sed -n 's/^0:://p' /proc/self/cgroup)" = /non-systemd
test "$(awk '$5=="/sys/fs/cgroup" && / - cgroup2 / {print $4}' /proc/self/mountinfo)" = /
test -z "$(cat /sys/fs/cgroup/cgroup.procs)"
for child in /sys/fs/cgroup/*; do
  test ! -d "$child" || test "$child" = /sys/fs/cgroup/non-systemd
done
for controller in cpu memory pids; do
  grep -qw "$controller" /sys/fs/cgroup/cgroup.controllers
done
printf 'PROVED_PRIVATE_ROOT=%s\n' "$root"
printf 'ROOT_INODE='; stat -c '%d:%i' /sys/fs/cgroup
printf 'BEFORE_CONTROLLERS='; cat /sys/fs/cgroup/cgroup.subtree_control
# This mount is rooted at the exact new distro node, not / or /wsl-user.
printf '+cpu +memory +pids\n' > /sys/fs/cgroup/cgroup.subtree_control
printf 'AFTER_CONTROLLERS='; cat /sys/fs/cgroup/cgroup.subtree_control
for controller in cpu memory pids; do
  grep -qw "$controller" /sys/fs/cgroup/cgroup.subtree_control
done
CG=/sys/fs/cgroup/qf-ha-$RUN-proof
test ! -e "$CG"
mkdir "$CG"
trap 'rmdir "$CG" 2>/dev/null || true' EXIT
printf '67108864\n' > "$CG/memory.max"
printf '0\n' > "$CG/memory.swap.max"
printf '16\n' > "$CG/pids.max"
printf '100000 100000\n' > "$CG/cpu.max"
/bin/sh -c 'printf "%s\n" "$$" > "$1/cgroup.procs"; printf "CHILD="; cat /proc/self/cgroup; for knob in memory.max memory.swap.max pids.max cpu.max; do printf "%s=" "$knob"; cat "$1/$knob"; done' bounded-proof "$CG"
test -z "$(cat "$CG/cgroup.procs")"
rmdir "$CG"
trap - EXIT
printf '%s\n' PRIVATE_CHILD_LIMITS_READ_BACK
