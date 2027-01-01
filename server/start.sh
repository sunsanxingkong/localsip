#!/bin/sh
# Start the LocalSIP server in the background (Linux / macOS).
cd "$(dirname "$0")" || exit 1
if [ -f localsip.pid ] && kill -0 "$(cat localsip.pid)" 2>/dev/null; then
  echo "LocalSIP already running (pid $(cat localsip.pid))"
  exit 0
fi
nohup python3 sip_server.py "$@" >> localsip.log 2>&1 &
echo $! > localsip.pid
sleep 1
echo "LocalSIP started (pid $(cat localsip.pid)), SIP UDP 5060, status http://localhost:8080/"
echo "Log: $(pwd)/localsip.log"
