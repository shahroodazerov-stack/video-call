# syntax=docker/dockerfile:1
# Aether gateway: static Go binaries on a distroless base. The image also holds the supporting services: run them with
# --entrypoint /sms or --entrypoint /moderation (README.md).
FROM golang:1.26-alpine AS build
ENV GOTOOLCHAIN=local CGO_ENABLED=0
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN go build -trimpath -ldflags="-s -w" -o /out/ ./cmd/gateway ./cmd/sms ./cmd/moderation

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/ /
USER nonroot:nonroot
EXPOSE 8443/tcp 8443/udp
ENTRYPOINT ["/gateway"]
