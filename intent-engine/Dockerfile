FROM node:20-alpine
WORKDIR /app
COPY server.js ./
COPY lib/ ./lib/
# server.js:41 requires ./tools/evolve-http.js (added by #210), so the layer below
# is not optional: a lib-only image built from HEAD dies at startup with
# "Cannot find module './tools/evolve-http.js'". Verified by building exactly that
# tree and watching it crash, then adding tools/ and watching it listen.
#
# tools/ holds the nine ORCHESTRATION_EXCLUDED files that engine-fingerprint.js
# deliberately keeps OUT of engineSha. Shipping them does not move the fingerprint;
# what moves it is server.js, which is in DEPENDENCIES and already shipped.
COPY tools/ ./tools/
ENV PORT=18091
EXPOSE 18091
CMD ["node", "server.js"]
