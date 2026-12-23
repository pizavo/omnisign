#!/bin/sh
# Takes "listen [::]:8080" out of the server block where the container has no IPv6. With IPv6 off in
# the kernel (ipv6.disable=1), nginx cannot open that socket and does not start; if_inet6, the list
# of the container's IPv6 addresses, is then missing. It is empty where a sysctl turns IPv6 off.
# The base image's entrypoint runs this script before nginx. A server block that cannot be changed,
# because it is mounted or the file system is read-only, gets a word of advice in the log instead.

conf=/etc/nginx/conf.d/default.conf
listener='^[[:space:]]*listen[[:space:]]+\[::\]:'

if ! grep -qs . /proc/net/if_inet6 && grep -qsE "$listener" "$conf" &&
	! sed -i -E "/$listener/d" "$conf" 2>/dev/null; then
	echo "$0: This container has no IPv6, and $conf cannot be changed. If nginx cannot open" \
		"[::]:8080, mount a copy of that file without its 'listen [::]' line." >&2
fi
