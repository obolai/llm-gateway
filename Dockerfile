FROM eclipse-temurin:25-jre
WORKDIR /app
COPY gateway/build/install/gateway/ ./
EXPOSE 8080
ENTRYPOINT ["bin/gateway"]
