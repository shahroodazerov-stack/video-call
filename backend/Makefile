.PHONY: proto test vet it compose-config build up down

# Regenerate Go bindings for proto/aether_wire.proto (pinned protoc 25.5 + protoc-gen-go v1.36.6).
proto:
	./scripts/gen_proto.sh

vet:
	go vet ./...

test:
	go test -race -count=1 ./...

# Integration tests against the docker compose stack (docker compose up -d first).
it:
	AETHER_IT=1 go test -count=1 -run Integration ./...

compose-config:
	docker compose config -q

build:
	CGO_ENABLED=0 go build -trimpath -o bin/ ./cmd/gateway ./cmd/sms ./cmd/moderation

up:
	docker compose up -d --build

down:
	docker compose down
