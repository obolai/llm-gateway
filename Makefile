COMMIT := $(shell git rev-parse --short HEAD)
IMG := llm/gateway:$(COMMIT)
IMG_CP := llm/control-plane:$(COMMIT)

.PHONY: help up down deploy smoke-lite policy test build db-forward admin-forward check-sdd

help:
	@grep -E '^[a-z-]+:.*#' Makefile | sed 's/:.*#/#/'
up:     ## kind create + postgres/redis (infra base only; never touches a deployed service)
	kind create cluster --config deploy/kind.yaml || true
	kubectl create namespace llm || true
	@# upsert: re-up refreshes all three values; a plain `create ... || true`
	@# would silently keep stale credentials, and a real failure must fail up
	kubectl -n llm create secret generic llm-secrets \
	  --from-literal=db-password="$${LLM_DB_PASSWORD:-llm-dev}" \
	  --from-literal=gateway-static-key="$${GATEWAY_STATIC_KEY:-$$(openssl rand -hex 24)}" \
	  --from-literal=llm-admin-token="$${LLM_ADMIN_TOKEN:-$$(openssl rand -hex 24)}" \
	  --from-literal=glm-api-key="$${GLM_API_KEY:?GLM_API_KEY must be set}" \
	  --from-literal=deepseek-api-key="$${DEEPSEEK_API_KEY:-}" \
	  --from-literal=minimax-api-key="$${MINIMAX_API_KEY:-}" \
	  --dry-run=client -o yaml | kubectl apply -f -
	kubectl apply -k deploy/base
	./deploy/verify-cluster.sh
	@echo "static key: $$(kubectl -n llm get secret llm-secrets -o jsonpath='{.data.gateway-static-key}' | base64 -d)"
down:   ## delete cluster
	kind delete cluster --name llm
deploy: ## installDist -> image -> kind load -> apply -k -> rollout -> smoke-lite
	./gradlew :gateway:installDist
	./gradlew :control-plane:installDist
	docker build -t $(IMG) .
	docker build -t $(IMG_CP) -f Dockerfile.control-plane .
	kind load docker-image $(IMG) --name llm
	kind load docker-image $(IMG_CP) --name llm
	mkdir -p build && rm -rf build/k8s && cp -R deploy build/k8s
	cp model-registry/registry.yaml build/k8s/overlays/kind/registry.yaml
	perl -pi -e 's/newTag: .*/newTag: "$(COMMIT)"/' build/k8s/overlays/kind/kustomization.yaml
	kubectl apply -k build/k8s/overlays/kind
	kubectl -n llm rollout status deployment/gateway --timeout=120s
	kubectl -n llm rollout status deployment/control-plane --timeout=120s
	$(MAKE) smoke-lite
smoke-lite:  ## end-to-end smoke through the kind NodePort (real token chain)
	./scripts/smoke-lite.sh
policy:  ## re-roll the model registry ConfigMap only (requires a prior deploy)
	@test -f build/k8s/overlays/kind/kustomization.yaml \
	  || { echo "no build tree — run make deploy once first"; exit 1; }
	cp model-registry/registry.yaml build/k8s/overlays/kind/registry.yaml
	kubectl apply -k build/k8s/overlays/kind
	kubectl -n llm rollout status deployment/gateway --timeout=120s
test:   ## all module tests
	./gradlew test
build:  ## all module builds
	./gradlew build
db-forward:  ## port-forward pg+redis to localhost (ctrl-c stops)
	@echo "forwarding :5432 :6379"
	@trap 'kill $$(jobs -p) 2>/dev/null || true' INT TERM EXIT; \
	kubectl -n llm port-forward svc/postgres 15432:5432 & \
	kubectl -n llm port-forward svc/redis 16379:6379 & \
	wait
admin-forward:  ## port-forward admin api to :8081 (ctrl-c stops)
	kubectl -n llm port-forward svc/control-plane 8081:80
check-sdd:   ## sdd skills must be a clean render of docs/sdd-standard.md
	@tmp=$$(mktemp -d); trap 'rm -rf "$$tmp"' EXIT; \
	SDD_SKILLS_DIR="$$tmp" ./scripts/render-sdd-skills.sh >/dev/null; \
	diff -r "$$tmp" .claude/skills >/dev/null \
	  || { echo "stale sdd projections: edit docs/sdd-standard.md, re-render (./scripts/render-sdd-skills.sh), commit both"; exit 1; }
	@echo "sdd projections clean"
