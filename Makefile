# One workspace for the Runtime, Cloud Agents and all clients.
.PHONY: all build install clients console control-plane java test images up e2e runtime
all: build
build: clients control-plane java

install:
	pnpm install --frozen-lockfile
	npm --prefix cloud-agents/control-plane/console ci --no-audit --no-fund

clients:
	pnpm run build

console:
	npm --prefix cloud-agents/control-plane/console run build

control-plane: console
	$(MAKE) -C cloud-agents/control-plane build

java:
	mvn -B -ntp -T1 package -DskipTests

test:
	pnpm test
	npm --prefix cloud-agents/control-plane/console test
	npm --prefix cloud-agents/control-plane/console run lint
	$(MAKE) -C cloud-agents/control-plane test
	mvn -B -ntp -T1 verify
	mvn -B -ntp -T1 spotless:check

images:
	tools/managed-native.sh build

up:
	tools/managed-native.sh up -d --wait

e2e:
	tools/managed-native.sh test-clients

runtime:
	pnpm install --frozen-lockfile
	pnpm run build
	mvn -B -ntp -T1 -f runtime/pom.xml package -DskipTests
