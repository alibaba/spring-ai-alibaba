# Managed Agents CLI and Runtime Host

With Go 1.26+ on Linux or macOS, build both commands from the same checkout.
Start at the Spring AI Alibaba repository root.

```bash
cd managed-agents/control-plane
go install ./cmd/mactl ./cmd/managed-agents-runtime-host
AS_CLI_BIN_DIR="$(go env GOBIN)"
if [ -z "$AS_CLI_BIN_DIR" ]; then
  AS_CLI_BIN_DIR="$(go env GOPATH)/bin"
fi
export PATH="$AS_CLI_BIN_DIR:$PATH"
mactl version
managed-agents-runtime-host -help
```

Go builds for the current machine and installs into `GOBIN`, or `$(go env GOPATH)/bin`
when unset. Persist the PATH setting in your shell configuration.

Install and authenticate a supported Coding Agent provider separately, then
connect to an existing Service:

```bash
mactl connect https://YOUR-SERVICE
mactl runtime status
mactl runtime stop
```

`mactl connect` prompts for credentials and starts Runtime Host. It does not deploy
the platform. Use [Docker Compose](https://github.com/alibaba/spring-ai-alibaba/blob/main/managed-agents/deploy/README.en.md)
for quick startup or [Helm](https://github.com/alibaba/spring-ai-alibaba/blob/main/managed-agents/helm/managed-agents/README.en.md)
for a Kubernetes production installation. `mactl install` is currently a placeholder.

This archive also contains `mactl` and `managed-agents-runtime-host` for its named platform.
If using the archive offline, verify its SHA-256 against the same Release's
`SHA256SUMS`, then put both executables together in a directory on PATH.

## 中文

在 Linux 或 macOS 上安装 Go 1.26+，从 Spring AI Alibaba 仓库根目录执行上面的命令，
使用同一份源码安装 CLI 和 Runtime Host，再配置 PATH。

另行安装并登录需要的 Coding Agent provider，然后通过 `mactl connect` 连接已有 Service。
CLI 会提示输入凭据并启动 Runtime Host；它不部署平台。快速启动使用
[Docker Compose](https://github.com/alibaba/spring-ai-alibaba/blob/main/managed-agents/deploy/README.md)，
Kubernetes 生产安装使用 [Helm](https://github.com/alibaba/spring-ai-alibaba/blob/main/managed-agents/helm/managed-agents/README.md)。
当前 `mactl install` 是占位命令。

本压缩包也包含对应平台的两个可执行文件。离线使用时，先通过同一 Release 的
`SHA256SUMS` 核对校验和，再将两个命令一起放入 PATH 目录。
