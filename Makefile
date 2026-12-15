# Managed Agents and Durable Runtime each have their own workspace.
.PHONY: all build install clients console control-plane java test images up e2e runtime
all: build
build: clients control-plane java
	$(MAKE) -C runtime all

install:
	pnpm install --frozen-lockfile
	$(MAKE) -C runtime install
	npm --prefix managed-agents/control-plane/console ci --no-audit --no-fund

clients:
	pnpm run build

console:
	npm --prefix managed-agents/control-plane/console run build

control-plane: console
	$(MAKE) -C managed-agents/control-plane build

java:
	mvn -B -ntp -T1 package -DskipTests

test:
	pnpm test
	$(MAKE) -C runtime test
	npm --prefix managed-agents/control-plane/console test
	npm --prefix managed-agents/control-plane/console run lint
	$(MAKE) -C managed-agents/control-plane test
	mvn -B -ntp -T1 verify
	mvn -B -ntp -T1 spotless:check

images:
	tools/managed-native.sh build

up:
	tools/managed-native.sh up -d --wait

e2e:
	tools/managed-native.sh test-clients

runtime:
	$(MAKE) -C runtime install
	$(MAKE) -C runtime all
