@echo off
rem Start the LocalSIP server on Windows (needs Python 3 from python.org).
cd /d %~dp0
echo LocalSIP starting: SIP UDP 5060, status http://localhost:8080/
echo Press Ctrl+C to stop.
py -3 sip_server.py %*
