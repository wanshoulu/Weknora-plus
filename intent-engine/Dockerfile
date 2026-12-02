FROM node:20-alpine
WORKDIR /app
COPY server.js ./
COPY lib/ ./lib/
ENV PORT=18091
EXPOSE 18091
CMD ["node", "server.js"]
