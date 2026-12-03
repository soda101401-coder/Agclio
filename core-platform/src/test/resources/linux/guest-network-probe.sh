#!/bin/sh
# Explicit device acceptance, never a startup hook. Only ordinary networks
# where Android policy permits direct Guest DNS (no VPN/active Private DNS).
if [ "$1" != "--direct-dns-approved" ]; then
    printf '%s\n' 'SKIPPED: confirm current Android policy permits direct Guest DNS'
    exit 2
fi
if [ ! -r /etc/resolv.conf ]; then
    printf '%s\n' 'RESOLVER=missing-or-unreadable'
    exit 2
fi
printf '%s\n' 'RESOLVER=readable'
run_check() {
    name=$1
    shift
    printf 'BEGIN %s\n' "$name"
    "$@"
    code=$?
    printf 'END %s exit=%s\n' "$name" "$code"
}
if command -v getent >/dev/null 2>&1; then
    run_check guest-nss getent hosts example.com
else
    printf '%s\n' 'guest-nss=MISSING'
fi
if command -v dig >/dev/null 2>&1; then
    # Inspect RCODE, flags (TC), answer type/count independently of dig exit.
    run_check udp-a dig +notcp +ignore +time=3 +tries=1 example.com A
    run_check udp-aaaa dig +notcp +ignore +time=3 +tries=1 example.com AAAA
    run_check tcp-a dig +tcp +time=3 +tries=1 example.com A
    run_check tcp-aaaa dig +tcp +time=3 +tries=1 example.com AAAA
    run_check negative dig +notcp +ignore +time=3 +tries=1 agclio-network-probe.invalid A
else
    printf '%s\n' 'wire-udp-tcp=MISSING'
fi
if command -v curl >/dev/null 2>&1; then
    run_check https curl -sS --no-insecure --no-proxy-insecure --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 12 -o /dev/null -w 'HTTP %{http_code}\n' https://example.com/
else
    printf '%s\n' 'https=MISSING'
fi
# Collection complete is NOT a connectivity pass.
printf '%s\n' 'agclio-network-collection=complete'
