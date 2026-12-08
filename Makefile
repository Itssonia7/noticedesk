.PHONY: db-test web-test java-test java-run ci-local fmt lint typecheck demo-status

# Schema tests for the SQL files in packages/db (applied to a throwaway test database).
# The Java backend's own schema comes from its Flyway migrations, applied on startup.
DATABASE_URL ?= postgres://noticedesk:noticedesk@localhost:5432/noticedesk_test

db-test:
	DATABASE_URL=$(DATABASE_URL) bash packages/db/tests/run_all.sh

web-test:
	cd apps/web && npm run typecheck && npm run lint && npm run build

# Java backend (port 9090).
java-test:
	cd noticedesk-java && mvn -q test

java-run:
	cd noticedesk-java && mvn spring-boot:run

ci-local: db-test web-test java-test

fmt:
	cd infra && terraform fmt -recursive || true

lint:
	cd apps/web && npm run lint

typecheck:
	cd apps/web && npm run typecheck
	cd packages/shared && npm run typecheck

# Print the active provider config so you know what's serving a request.
demo-status:
	@echo "LLM_PROVIDER_PRIMARY = $${LLM_PROVIDER_PRIMARY:-stub}"
	@echo "OCR_PROVIDER_PRIMARY = $${OCR_PROVIDER_PRIMARY:-stub}"
	@echo "CITATION_PROVIDER    = $${CITATION_PROVIDER:-stub}"
	@echo "ANTHROPIC_API_KEY    = $${ANTHROPIC_API_KEY:+set}"
	@echo "INDIANKANOON_API_TOKEN = $${INDIANKANOON_API_TOKEN:+set}"
