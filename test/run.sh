#!/bin/bash
# Starts a throwaway Pulse server on :8080 and the echo bot. Nothing here touches the real server.
set -e
cd "$(dirname "$0")"
npm install --silent --no-audit --no-fund
cp ../server/index.js server.js; cp ../server/grant.js .
PORT=8080 JWT_SECRET=test FILES_DIR="$PWD/files" FILES_MIN_FREE=0 nohup node -r ./pgl.js server.js > server.log 2>&1 &
for i in $(seq 30); do curl -fs localhost:8080/health && break; sleep 1; done
nohup node bot.js > bot.log 2>&1 &
nohup node bot.js helper > helper.log 2>&1 &
for i in $(seq 30); do grep -q ready bot.log && break; sleep 1; done
for i in $(seq 30); do grep -q ready helper.log && break; sleep 1; done
grep ready bot.log helper.log
nohup node proxy.js > proxy.log 2>&1 &
