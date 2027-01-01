#!/bin/sh
cd "$(dirname "$0")" || exit 1
if [ -f localsip.pid ] && kill -0 "$(cat localsip.pid)" 2>/dev/null; then
  kill "$(cat localsip.pid)"
  rm -f localsip.pid
  echo "LocalSIP stopped"
else
  echo "LocalSIP is not running"
fi
