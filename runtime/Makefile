.PHONY: all install ts java test
all: ts java
install:
	pnpm install --frozen-lockfile
ts:
	pnpm run build
java:
	mvn -B -ntp -f java/pom.xml package -DskipTests
test: all
	pnpm test
	mvn -B -ntp -f java/pom.xml -Pagentscope test
