# Thin wrapper over the scripts; run from the repo root as `make -C e2e <target>`.
.PHONY: e2e up test down
CASE ?=

e2e: up test          ## up + all cases (leaves the stack running for re-runs)

up:                   ## cluster + Knative + DWS chart 1.2.0 + WireMock
	./up.sh

test:                 ## all cases, or one: make test CASE=deploy-new
	./test.sh $(CASE)

down:                 ## delete the kind cluster (or the release + namespace with E2E_CONTEXT)
	./down.sh
