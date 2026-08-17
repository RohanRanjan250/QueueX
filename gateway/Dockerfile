FROM node:22-alpine
WORKDIR /app
COPY package.json server.js ./
USER node
EXPOSE 9090
HEALTHCHECK --interval=5s --timeout=2s CMD wget -qO- http://localhost:9090/health || exit 1
CMD ["node", "server.js"]
