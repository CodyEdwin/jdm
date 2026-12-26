.PHONY: build run test smoke extension-test extension-lint extension-build extension-e2e screenshots release install

build:
	./mvnw -q -B -DskipTests package

run: build
	java -jar target/jdm-1.0.0.jar

test:
	./mvnw -B verify

smoke: build
	python3 scripts/smoke_e2e.py --jar target/jdm-1.0.0.jar

extension-test:
	npm run test:extension

extension-lint:
	npm run lint:extension

extension-build:
	npm run build:extension

extension-e2e: build extension-build
	npm run test:extension-e2e

screenshots:
	./scripts/generate-screenshots.sh

release:
	./scripts/build-release.sh

install: release
	./scripts/install-linux.sh
