#!/bin/sh
# Read-only capability observation in the NEW distro only. No mkdir/mount/controller writes.
set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
printf '%s\n' 'READONLY_CAPABILITY_OBSERVATION_NOT_ENFORCEMENT_PROOF'
uname -r
for who in self 1; do
    for ns in cgroup mnt pid; do
        printf '%s/%s=' "$who" "$ns"
        readlink "/proc/$who/ns/$ns" || true
    done
    printf '%s\n' "$who/cgroup:"
    cat "/proc/$who/cgroup"
done
printf '%s\n' 'cgroup2 mounts (mount root / mount point / options):'
awk '/ - cgroup2 / {print $4, $5, $6}' /proc/self/mountinfo
root=/sys/fs/cgroup
test -r "$root/cgroup.controllers" || { printf '%s\n' 'MISSING_CGROUP_V2'; exit 2; }
mountroot=$(awk '$5=="/sys/fs/cgroup" && / - cgroup2 / {print $4}' /proc/self/mountinfo)
current=$(sed -n 's/^0:://p' /proc/self/cgroup)
case "$mountroot:$current" in
    /:/*) here=$root$current ;;
    *) here=$root; printf '%s\n' 'NONTRIVIAL_MOUNT_ROOT: operator must resolve ancestor mapping; do not bootstrap automatically.' ;;
esac
here=${here%/}
printf 'current reported=%s, mount root=%s, candidate current dir=%s\n' "$current" "$mountroot" "$here"
while :; do
    case "$here" in "$root"|"$root"/*) ;; *) break ;; esac
    printf 'ANCESTOR=%s\n' "$here"
    for k in cgroup.type cgroup.controllers cgroup.subtree_control memory.max memory.swap.max pids.max cpu.max; do
        if test -r "$here/$k"; then printf '%s=' "$k"; cat "$here/$k"; fi
    done
    [ "$here" != "$root" ] || break
    here=$(dirname "$here")
done
missing=0
for controller in memory pids cpu; do
    if ! grep -qw "$controller" "$root/cgroup.subtree_control"; then
        printf 'NOT_DELEGATED_TO_ROOT_CHILDREN=%s\n' "$controller"
        missing=1
    fi
done
if [ "$missing" = 1 ] || ! test -w "$root"; then
    printf '%s\n' 'BLOCKED: no proved independently writable bounded test scope; do not bootstrap or enable shared parent controllers.'
    exit 2
fi
printf '%s\n' 'VISIBLE_POTENTIAL_ONLY: coordinator must approve scope mapping; bootstrap must still create/read back its OWN bounded child before any package/build work.'
