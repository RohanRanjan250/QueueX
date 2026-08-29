FROM node:22-alpine
WORKDIR /app
COPY package.json server.js ./
USER node
EXPOSE 9090
HEALTHCHECK --interval=5s --timeout=2s CMD wget -T 2 -qO- http://127.0.0.1:9090/health >/dev/null || exit 1
CMD ["node", "server.js"]
