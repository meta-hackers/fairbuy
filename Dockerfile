# syntax=docker/dockerfile:1
# FairBuy JVM production image: Node builds the frontend, Maven (Java 25)
# builds the Spring Boot 4.2.0 backend, JRE 25 runs the single fat jar that
# serves both. Render deploys the GraalVM native variant (Dockerfile.native,
# see render.yaml); this file remains the JVM rollback image with identical
# application code and database schema. Local parity:
#   docker build -t fairbuy . && docker run --rm -p 4000:4000 ...

FROM docker.io/library/node:24-alpine AS frontend
WORKDIR /app
COPY package.json package-lock.json ./
COPY packages/core/package.json packages/core/
COPY frontend/package.json frontend/
RUN npm ci --include=dev
COPY tsconfig.json ./
COPY packages/core packages/core
COPY frontend frontend
RUN npm run build -w @fairbuy/frontend

FROM docker.io/library/eclipse-temurin:25-jdk-alpine AS backend
WORKDIR /app/backend
COPY backend/pom.xml backend/mvnw ./
COPY backend/.mvn ./.mvn
RUN ./mvnw -B -q dependency:go-offline || true
COPY backend/src ./src
RUN ./mvnw -B package -DskipTests

FROM docker.io/library/eclipse-temurin:25-jre-alpine
WORKDIR /app
RUN addgroup -S fairbuy && adduser -S fairbuy -G fairbuy
COPY --from=backend /app/backend/target/fairbuy-backend-1.0.0.jar /app/app.jar
COPY --from=frontend /app/frontend/dist /app/frontend/dist
COPY backoffice /app/backoffice
COPY certs /app/certs
USER fairbuy
EXPOSE 4000
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
