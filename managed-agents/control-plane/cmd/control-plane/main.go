// Copyright 2024-2026 the original author or authors.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package main

import (
	"context"
	"crypto/sha256"
	"flag"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/go-logr/logr"
	"github.com/google/uuid"
	"k8s.io/apimachinery/pkg/runtime"
	utilruntime "k8s.io/apimachinery/pkg/util/runtime"
	"k8s.io/client-go/kubernetes"
	clientgoscheme "k8s.io/client-go/kubernetes/scheme"
	"k8s.io/client-go/rest"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/healthz"
	"sigs.k8s.io/controller-runtime/pkg/log/zap"
	metricsserver "sigs.k8s.io/controller-runtime/pkg/metrics/server"
	"sigs.k8s.io/controller-runtime/pkg/webhook/admission"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/api/v1alpha1"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/agentservice"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/artifact"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/automation"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/controller"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/dataplane"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/discovery"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/features"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/httpapi"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/policychanges"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/prober"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/product"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/realtime"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/runtimewire"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/sessionops"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	_ "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store/memory"
	_ "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store/postgres"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/taskauth"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/tracing"
	buildversion "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/version"
)

var (
	version   = buildversion.Version
	gitCommit = "unknown"
	buildDate = "unknown"
)

var (
	scheme = runtime.NewScheme()
)

// distributorAdapter adapts runtimewire.Distributor (proto ConfigType) to the
// controller.ConfigDistributor interface (int32 configType).
type distributorAdapter struct {
	dist *runtimewire.Distributor
}

func (a *distributorAdapter) PushConfig(tenant, namespace, agentName string, configType int32, resources interface{}) error {
	return a.dist.PushConfig(tenant, namespace, agentName, runtimewire.ConfigType(configType), resources)
}

func (a *distributorAdapter) ForgetAgent(namespace, agentName string) {
	a.dist.ForgetAgent(namespace, agentName)
}

// sessionSinkAdapter adapts the runtimewire.EventSink interface (proto types) to the
// controller.SessionEventSink (neutral types), so upstream gRPC reports reach
// the runtime Store without coupling the controller package to runtimewire.
type sessionSinkAdapter struct {
	sink *controller.SessionEventSink
}

func (a *sessionSinkAdapter) HandleConnect(tenant, namespace, agentID, bindingID, agentKey, instanceKey string, generation int64, runtimeName, sdkVersion string, capabilities []string) {
	a.sink.ApplyInstanceConnect(context.Background(), tenant, namespace, agentID, bindingID, agentKey, instanceKey,
		generation, runtimeName, sdkVersion, capabilities)
}

func (a *sessionSinkAdapter) HandleDisconnect(tenant, namespace, agentID, bindingID, instanceKey string, generation int64) {
	a.sink.ApplyInstanceDisconnect(context.Background(), tenant, namespace, agentID, bindingID, instanceKey, generation)
}

func (a *sessionSinkAdapter) HandleSessionReport(identity runtimewire.ReportIdentity, report *runtimewire.SessionReport) {
	if report == nil {
		return
	}
	observed := make([]controller.ObservedSession, 0, len(report.Sessions))
	for _, s := range report.Sessions {
		if s == nil {
			continue
		}
		observed = append(observed, controller.ObservedSession{
			ID:                    s.GetSessionId(),
			Phase:                 s.GetPhase(),
			MessageCount:          s.GetMessageCount(),
			PromptTokens:          s.GetPromptTokens(),
			CompletionTokens:      s.GetCompletionTokens(),
			ContextPressure:       s.GetContextPressure(),
			Framework:             s.GetFramework(),
			FrameworkVersion:      s.GetFrameworkVersion(),
			ContextHash:           s.GetContextHash(),
			IsCompacted:           s.GetIsCompacted(),
			EffectiveMessageCount: s.GetEffectiveMessageCount(),
		})
	}
	a.sink.ApplySessionReport(context.Background(), reportIdentity(identity), observed)
}

// HandleEventReport maps an RuntimeProtocol Level-2 event batch to the store sink.
func (a *sessionSinkAdapter) HandleEventReport(identity runtimewire.ReportIdentity, report *runtimewire.EventReport) *runtimewire.EventReportAck {
	ack := &runtimewire.EventReportAck{}
	if report == nil {
		return ack
	}
	ack.ReportId = report.GetReportId()
	if len(report.Events) == 0 {
		return ack
	}
	events := make([]controller.ObservedEvent, 0, len(report.Events))
	for _, e := range report.Events {
		if e == nil {
			continue
		}
		events = append(events, controller.ObservedEvent{
			SessionID:     e.GetSessionId(),
			Seq:           e.GetSeq(),
			EventType:     e.GetEventType(),
			OccurredAt:    unixMsToTime(e.GetOccurredAt()),
			Role:          e.GetRole(),
			Content:       e.GetContent(),
			ToolName:      e.GetToolName(),
			ToolInput:     e.GetToolInput(),
			ToolOutput:    e.GetToolOutput(),
			TokensIn:      e.GetTokensIn(),
			TokensOut:     e.GetTokensOut(),
			DurationMs:    e.GetDurationMs(),
			FrameworkMeta: e.GetFrameworkMeta(),
		})
	}
	committed, err := a.sink.ApplyEventReport(context.Background(), reportIdentity(identity), events)
	if err != nil {
		ack.Error = err.Error()
	}
	for sessionID, seq := range committed {
		ack.Committed = append(ack.Committed, &runtimewire.SessionEventCursor{SessionId: sessionID, CommittedSeq: seq})
	}
	return ack
}

// HandleContextReport maps an RuntimeProtocol Level-4 context report to the store sink.
func (a *sessionSinkAdapter) HandleContextReport(identity runtimewire.ReportIdentity, report *runtimewire.ContextReport) {
	if report == nil {
		return
	}
	a.sink.ApplyContextReport(context.Background(), reportIdentity(identity), controller.ObservedContext{
		SessionID:            report.GetSessionId(),
		ContextHash:          report.GetContextHash(),
		CapturedAt:           unixMsToTime(report.GetCapturedAt()),
		SystemPrompt:         report.GetSystemPrompt(),
		Messages:             report.GetMessages(),
		Tools:                report.GetTools(),
		IsCompacted:          report.GetIsCompacted(),
		CompactionSummary:    report.GetCompactionSummary(),
		OriginalMessageCount: report.GetOriginalMessageCount(),
		CompactedAt:          unixMsToTimePtr(report.GetCompactedAt()),
		TotalTokens:          report.GetTotalTokens(),
		MaxTokens:            report.GetMaxTokens(),
		Framework:            report.GetFramework(),
		FrameworkState:       report.GetFrameworkState(),
	})
}

// HandleInventoryReport maps an RuntimeProtocol inventory report to the store sink.
func (a *sessionSinkAdapter) HandleInventoryReport(identity runtimewire.ReportIdentity, report *runtimewire.InventoryReport) {
	if report == nil {
		return
	}
	inv := controller.ObservedInventory{}
	for _, sa := range report.GetSubagents() {
		inv.Subagents = append(inv.Subagents, controller.ObservedSubagent{
			Name:          sa.GetName(),
			Description:   sa.GetDescription(),
			Tools:         sa.GetTools(),
			WorkspaceMode: sa.GetWorkspaceMode(),
			URL:           sa.GetUrl(),
			InvokeCount:   sa.GetInvokeCount(),
			LastInvokedAt: unixMsToTimePtr(sa.GetLastInvokedAt()),
		})
	}
	for _, ws := range report.GetWorkspaces() {
		inv.Workspaces = append(inv.Workspaces, controller.ObservedWorkspace{
			Path:      ws.GetPath(),
			Mode:      ws.GetMode(),
			SizeBytes: ws.GetSizeBytes(),
			OwnerRef:  ws.GetOwnerRef(),
		})
	}
	if h := report.GetHealth(); h != nil {
		inv.Healthy = h.GetHealthy()
		inv.HealthReason = h.GetReason()
		inv.ActiveSessions = h.GetActiveSessions()
	}
	a.sink.ApplyInventoryReport(context.Background(), reportIdentity(identity), inv)
}

func reportIdentity(identity runtimewire.ReportIdentity) controller.RuntimeReportIdentity {
	return controller.RuntimeReportIdentity{
		Tenant:             identity.Tenant,
		Namespace:          identity.Namespace,
		AgentID:            identity.AgentID,
		BindingID:          identity.BindingID,
		AgentKey:           identity.AgentKey,
		InstanceKey:        identity.InstanceKey,
		InstanceGeneration: identity.InstanceGeneration,
	}
}

func (a *sessionSinkAdapter) HandleExecutionAttemptReport(tenant, namespace, agentID, bindingID, instanceKey string, instanceGeneration int64, report *runtimewire.ExecutionAttemptReport) error {
	if report == nil {
		return store.ErrForbidden
	}
	attemptID, err := uuid.Parse(report.GetAttemptId())
	if err != nil {
		return store.ErrForbidden
	}
	taskID, err := uuid.Parse(report.GetAgentTaskId())
	if err != nil {
		return store.ErrForbidden
	}
	runID, err := uuid.Parse(report.GetRunId())
	if err != nil {
		return store.ErrForbidden
	}
	nodeID, err := uuid.Parse(report.GetNodeId())
	if err != nil {
		return store.ErrForbidden
	}
	inputIDs := make([]uuid.UUID, 0, len(report.GetInputIds()))
	for _, raw := range report.GetInputIds() {
		if id, parseErr := uuid.Parse(raw); parseErr == nil {
			inputIDs = append(inputIDs, id)
		} else {
			return store.ErrForbidden
		}
	}
	return a.sink.ApplyExecutionAttemptReport(context.Background(), tenant, namespace, agentID, bindingID, instanceKey, instanceGeneration,
		attemptID, taskID, runID, nodeID, report.GetGeneration(), report.GetAction(), inputIDs,
		report.GetContent(), report.GetResult(), report.GetCheckpoint(), report.GetUsage(),
		report.GetErrorCode(), report.GetErrorMessage(), report.GetAttemptToken(), report.GetIdempotencyKey())
}

func (a *sessionSinkAdapter) HandleConversationTurnReport(identity runtimewire.ReportIdentity, report *runtimewire.ConversationTurnReport) error {
	if report == nil {
		return store.ErrForbidden
	}
	return a.sink.ApplyConversationTurnReport(context.Background(), reportIdentity(identity), controller.ObservedConversationTurn{
		InvocationID: report.GetInvocationId(), ConversationID: report.GetConversationId(), TurnID: report.GetTurnId(),
		SessionID: report.GetSessionId(), Generation: report.GetGeneration(), Action: report.GetAction(),
		Sequence: report.GetSequence(), Payload: report.GetPayload(), ErrorCode: report.GetErrorCode(),
		ErrorMessage: report.GetErrorMessage(),
	})
}

// unixMsToTime converts unix milliseconds to UTC time; 0 yields the zero time.
func unixMsToTime(ms int64) time.Time {
	if ms <= 0 {
		return time.Time{}
	}
	return time.UnixMilli(ms).UTC()
}

func unixMsToTimePtr(ms int64) *time.Time {
	if ms <= 0 {
		return nil
	}
	t := time.UnixMilli(ms).UTC()
	return &t
}

func init() {
	utilruntime.Must(clientgoscheme.AddToScheme(scheme))
	utilruntime.Must(v1alpha1.AddToScheme(scheme))
}

func main() {
	var (
		metricsAddr           string
		probeAddr             string
		httpAddr              string
		grpcAddr              string
		enableLeaderElection  bool
		serviceEventRetention time.Duration
		enableRuntimeProtocol bool
		enableExperimental    bool
		enableWebhook         bool
		showVersion           bool
		apiAuthToken          string
		apiTLSCert            string
		apiTLSKey             string
		enableKubeAuth        bool
		logFormat             string
		otelEndpoint          string
		traceSampling         float64
		grpcTLSCert           string
		grpcTLSKey            string
		grpcTLSCA             string

		agentServiceURL  string
		executionSlots   int
		workerBatch      int
		healthCheck      bool
		enableKubernetes bool
		enableProduct    bool
		productDSN       string
		productJWTSecret string
		productToken     string
		workspaceRoot    string
		staticDir        string
		artifactRoot     string
		seedUsers        bool

		storageDriver          string
		storageDSN             string
		schemaMode             string
		migrateOnly            bool
		storageMaxOpenConns    int
		storageMaxIdleConns    int
		storageConnMaxLifetime time.Duration
		retentionSessionEvents time.Duration
		retentionSnapshots     time.Duration
		retentionContexts      time.Duration
		retentionMetrics       time.Duration
		enableHostedStore      bool
		enableRuntimeHost      bool
		retentionBusQueue      time.Duration
		retentionBusLog        time.Duration
		retentionAsyncTools    time.Duration
		retentionSandboxSnaps  time.Duration
		retentionTasks         time.Duration
		taskSweepInterval      time.Duration
		taskOrphanTimeout      time.Duration
		runtimeSweepInterval   time.Duration
		runtimeOfflineTimeout  time.Duration
		scopeMode              string
		defaultTenant          string
		defaultNamespace       string
		allowLocalEnvironment  bool
		localDev               bool
		enableRuntimeWorkers   bool
	)

	defaultRetention := store.DefaultRetention()
	productDefaults := product.DefaultConfig()

	flag.StringVar(&metricsAddr, "metrics-bind-address", ":8181", "The address the metrics endpoint binds to.")
	flag.StringVar(&probeAddr, "health-probe-bind-address", ":8182", "The address the probe endpoint binds to.")
	flag.StringVar(&httpAddr, "http-bind-address", envOr("CONTROL_PLANE_HTTP_BIND", ":8080"),
		"The address the REST API server binds to. Serves the Kubernetes-native API, the Managed Agents API, and the console SPA.")
	flag.StringVar(&grpcAddr, "grpc-bind-address", ":15010", "The address the Runtime Protocol gRPC server binds to.")
	flag.BoolVar(&enableLeaderElection, "leader-elect", false, "Enable leader election.")
	flag.DurationVar(&serviceEventRetention, "service-event-retention", 30*24*time.Hour, "Retention of completed public Invocation events; 0 disables pruning. Snapshots remain available.")
	flag.BoolVar(&enableRuntimeProtocol, "enable-runtime-protocol", true,
		"Enable the RuntimeProtocol data plane protocol (gRPC coordination, config push). On by default.")
	flag.BoolVar(&enableExperimental, "enable-experimental", false,
		"Enable experimental sandbox provisioning. Off by default.")
	flag.BoolVar(&enableWebhook, "enable-webhook", false, "Enable the Agent validating admission webhook (requires serving certs).")
	flag.BoolVar(&showVersion, "version", false, "Print version information and exit.")
	flag.StringVar(&apiAuthToken, "api-auth-token", os.Getenv("MANAGED_AGENTS_API_TOKEN"),
		"Optional bearer token required for REST API access. Empty disables auth.")
	flag.StringVar(&apiTLSCert, "api-tls-cert", "", "TLS certificate file for REST API server.")
	flag.StringVar(&apiTLSKey, "api-tls-key", "", "TLS key file for REST API server.")
	flag.BoolVar(&enableKubeAuth, "enable-kube-auth", false, "Enable Kubernetes TokenReview authentication for REST API.")
	flag.StringVar(&logFormat, "log-format", "json", "Log output format: json (default) or console (human-readable).")
	flag.StringVar(&otelEndpoint, "otel-endpoint", "", "OpenTelemetry collector endpoint (empty disables tracing).")
	flag.Float64Var(&traceSampling, "trace-sampling", 1.0, "Trace sampling rate (0.0-1.0).")
	flag.StringVar(&grpcTLSCert, "grpc-tls-cert", "", "TLS certificate for gRPC server.")
	flag.StringVar(&grpcTLSKey, "grpc-tls-key", "", "TLS key for gRPC server.")
	flag.StringVar(&grpcTLSCA, "grpc-tls-ca", "", "CA certificate for client verification (enables mTLS).")

	flag.BoolVar(&healthCheck, "healthcheck", false,
		"Probe the local REST API and exit 0 when healthy. Intended for container health checks.")
	flag.StringVar(&agentServiceURL, "agent-service-url", envOr("MANAGED_AGENTS_AGENT_SERVICE_URL", envOr("AGENT_SERVICE_URL", "http://127.0.0.1:8084")), "Agent Service URL shared by integrated execution and scheduling.")
	flag.IntVar(&executionSlots, "execution-slots", 0, "Maximum concurrent advances per execution worker per replica (0 for unlimited).")
	flag.IntVar(&workerBatch, "worker-batch", 64, "Maximum tasks/events selected per execution worker pass (1..128).")
	flag.BoolVar(&enableRuntimeWorkers, "enable-runtime-workers", envBool("CONTROL_PLANE_ENABLE_RUNTIME_WORKERS", os.Getenv("CONTROL_PLANE_PRODUCT_DSN") != ""), "Run integrated execution workers on every replica; defaults on with a product database and off for SDK-only servers.")
	flag.BoolVar(&enableKubernetes, "enable-kubernetes", envBool("CONTROL_PLANE_ENABLE_KUBERNETES", true),
		"Connect to Kubernetes for CRD-backed APIs, reconcilers, and RuntimeProtocol. Disable to run the control plane standalone.")
	flag.BoolVar(&enableProduct, "enable-product", envBool("CONTROL_PLANE_ENABLE_PRODUCT", true),
		"Serve the Managed Agents control plane (/api/*, console SPA) from this process. Requires --product-dsn.")
	flag.StringVar(&productDSN, "product-dsn", envOr("CONTROL_PLANE_PRODUCT_DSN", ""),
		"PostgreSQL DSN for the Managed Agents control plane (schema cp). Empty leaves that API unmounted.")
	flag.StringVar(&productJWTSecret, "jwt-secret", envOr("MANAGED_AGENTS_JWT_SECRET", productDefaults.JWTSecret),
		"HMAC secret for console JWTs (minimum 32 characters).")
	flag.StringVar(&productToken, "internal-token", envOr("MANAGED_AGENTS_INTERNAL_TOKEN", productDefaults.InternalToken),
		"Shared token required on /api/internal/* by data plane and scheduler.")
	flag.StringVar(&workspaceRoot, "workspace-root", envOr("CONTROL_PLANE_WORKSPACE_ROOT", productDefaults.WorkspaceRoot),
		"Filesystem root for agent workspaces.")
	flag.StringVar(&staticDir, "static-dir", envOr("CONTROL_PLANE_STATIC_DIR", ""),
		"Directory holding the built console SPA. Empty disables static serving.")
	flag.StringVar(&artifactRoot, "artifact-root", envOr("CONTROL_PLANE_ARTIFACT_ROOT", "./data/artifacts"),
		"Root for the local Artifact provider. Production deployments should mount durable shared object storage here.")
	flag.BoolVar(&seedUsers, "seed-users", envBool("CONTROL_PLANE_SEED_USERS", true),
		"Seed default console users when the users table is empty.")
	flag.BoolVar(&localDev, "local-dev", envBool("MANAGED_AGENTS_LOCAL_DEV", false),
		"Run local single-user development without end-user authentication or authorization.")
	flag.BoolVar(&allowLocalEnvironment, "allow-local-environment", envBool("MANAGED_AGENTS_ALLOW_LOCAL_ENVIRONMENT", false),
		"Allow Managed Agents to bind host-local filesystem and shell environments. Disabled by default; enable only for trusted development installations.")
	flag.StringVar(&scopeMode, "scope-mode", envOr("CONTROL_PLANE_SCOPE_MODE", httpapi.ScopeModeSingle),
		"Scope selection mode: single fixes and hides tenant/namespace; multi allows explicit selection.")
	flag.StringVar(&defaultTenant, "default-tenant", envOr("CONTROL_PLANE_DEFAULT_TENANT", "default"),
		"Authoritative tenant in single scope mode.")
	flag.StringVar(&defaultNamespace, "default-namespace", envOr("CONTROL_PLANE_DEFAULT_NAMESPACE", "default"),
		"Authoritative namespace in single scope mode.")

	flag.StringVar(&storageDriver, "storage-driver", store.DriverMemory,
		"Runtime data storage driver: memory (dev/test, non-durable) or postgres (production).")
	flag.StringVar(&storageDSN, "storage-dsn", os.Getenv("CONTROL_PLANE_STORAGE_DSN"),
		"PostgreSQL DSN for the storage driver (e.g. postgres://user:pass@host:5432/controlplane?sslmode=require). Required when --storage-driver=postgres.")
	flag.StringVar(&schemaMode, "schema-mode", "validate", "validate for replicas, migrate only for explicit local initialization.")
	flag.BoolVar(&migrateOnly, "migrate-only", false, "Initialize the runtime and enabled product schemas, then exit before starting HTTP, controllers, or workers.")
	flag.IntVar(&storageMaxOpenConns, "storage-max-open-conns", 20, "Maximum open connections to the storage backend.")
	flag.IntVar(&storageMaxIdleConns, "storage-max-idle-conns", 5, "Maximum idle connections to the storage backend.")
	flag.DurationVar(&storageConnMaxLifetime, "storage-conn-max-lifetime", 30*time.Minute, "Maximum lifetime of a storage backend connection.")
	flag.DurationVar(&retentionSessionEvents, "retention-session-events", defaultRetention.SessionEvents, "Retention window for session events; 0 keeps complete history.")
	flag.DurationVar(&retentionSnapshots, "retention-snapshots", defaultRetention.Snapshots, "Retention window for session snapshots and metrics.")
	flag.DurationVar(&retentionContexts, "retention-context-snapshots", defaultRetention.ContextSnapshots, "Retention window for full context snapshots.")
	flag.DurationVar(&retentionMetrics, "retention-metrics", defaultRetention.Metrics, "Retention window for token/agent metrics.")
	flag.BoolVar(&enableHostedStore, "enable-hosted-store", envBool("CONTROL_PLANE_ENABLE_HOSTED_STORE", false),
		"Enable the hosted DistributedStore API (/api/v1/dp/*) for data-plane coordination.")
	flag.BoolVar(&enableRuntimeHost, "enable-runtime-host", envBool("CONTROL_PLANE_ENABLE_RUNTIME_HOST", true),
		"Enable the Runtime Host registration and execution protocol.")
	flag.DurationVar(&retentionBusQueue, "retention-bus-queue", defaultRetention.BusQueue, "Retention window for undrained hosted bus queue entries.")
	flag.DurationVar(&retentionBusLog, "retention-bus-log", defaultRetention.BusLog, "Retention window for hosted bus replay log entries.")
	flag.DurationVar(&retentionAsyncTools, "retention-async-tools", defaultRetention.AsyncTools, "Retention window for hosted async tool records.")
	flag.DurationVar(&retentionSandboxSnaps, "retention-sandbox-snapshots", defaultRetention.SandboxSnapshots, "Retention window for hosted sandbox snapshot blobs.")
	flag.DurationVar(&retentionTasks, "retention-tasks", defaultRetention.Tasks, "Retention window for terminal hosted subagent task records.")
	flag.DurationVar(&taskSweepInterval, "task-sweep-interval", time.Minute, "Interval for hosted subagent task orphan sweeps.")
	flag.DurationVar(&taskOrphanTimeout, "task-orphan-timeout", 10*time.Minute, "Mark non-terminal hosted tasks FAILED when last_updated_at is older than this.")
	flag.DurationVar(&runtimeSweepInterval, "runtime-sweep-interval", 10*time.Second,
		"Interval for Runtime Host health and execution lease convergence.")
	flag.DurationVar(&runtimeOfflineTimeout, "runtime-offline-timeout", 45*time.Second,
		"Mark Runtime Hosts and Agent instances offline after this heartbeat gap.")
	flag.Parse()
	// The full Service owns execution. The SDK-only Kubernetes controller keeps
	// its existing resource-only default and needs no Agent Service or runtime secrets.
	if os.Getenv("CONTROL_PLANE_ENABLE_RUNTIME_WORKERS") == "" {
		explicit := false
		flag.Visit(func(f *flag.Flag) {
			if f.Name == "enable-runtime-workers" {
				explicit = true
			}
		})
		if !explicit {
			enableRuntimeWorkers = enableProduct && strings.TrimSpace(productDSN) != ""
		}
	}
	if executionSlots < 0 || workerBatch < 1 || workerBatch > 128 {
		fmt.Fprintln(os.Stderr, "execution slots must be nonnegative and worker batch must be between 1 and 128")
		os.Exit(2)
	}
	if migrateOnly {
		schemaMode = "migrate"
	}
	scopeMode = strings.ToLower(strings.TrimSpace(scopeMode))
	if scopeMode != httpapi.ScopeModeSingle && scopeMode != httpapi.ScopeModeMulti {
		fmt.Fprintf(os.Stderr, "invalid --scope-mode %q: expected single or multi\n", scopeMode)
		os.Exit(2)
	}
	if strings.TrimSpace(defaultTenant) == "" || strings.TrimSpace(defaultNamespace) == "" {
		fmt.Fprintln(os.Stderr, "--default-tenant and --default-namespace must not be empty")
		os.Exit(2)
	}

	if showVersion {
		fmt.Printf("control-plane %s (commit: %s, built: %s)\n", version, gitCommit, buildDate)
		os.Exit(0)
	}

	if healthCheck {
		if err := probeSelf(httpAddr); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		os.Exit(0)
	}

	if enableRuntimeWorkers && !migrateOnly {
		if !localDev && (len(productToken) < 32 || len(productJWTSecret) < 32) {
			fmt.Fprintln(os.Stderr, "integrated execution requires stable internal and JWT secrets of at least 32 bytes")
			os.Exit(2)
		}
		if storageDriver == store.DriverPostgres && len(os.Getenv("MANAGED_AGENTS_VAULT_MASTER_KEY")) < 32 {
			fmt.Fprintln(os.Stderr, "integrated PostgreSQL execution requires MANAGED_AGENTS_VAULT_MASTER_KEY of at least 32 bytes")
			os.Exit(2)
		}
	}

	// Structured logging: default to production JSON; use console mode for
	// local development via --log-format=console or MANAGED_AGENTS_DEV_LOG=true.
	opts := zap.Options{
		Development: false,
	}
	if logFormat == "console" || os.Getenv("MANAGED_AGENTS_DEV_LOG") == "true" {
		opts.Development = true
	}
	ctrl.SetLogger(zap.New(zap.UseFlagOptions(&opts)))
	logger := ctrl.Log.WithName("setup")
	logger.Info("starting Control Plane", "version", version, "commit", gitCommit, "buildDate", buildDate)

	if otelEndpoint != "" {
		shutdownTracing, err := tracing.Init(context.Background(), otelEndpoint, traceSampling)
		if err != nil {
			logger.Error(err, "failed to initialize tracing")
		} else {
			defer shutdownTracing()
			logger.Info("OpenTelemetry tracing initialized", "endpoint", otelEndpoint)
		}
	}

	// Open the runtime data store (sessions, events, context snapshots,
	// metrics, Issue collaboration, and AgentTasks). Memory is the default for local/dev use
	// and unit tests; it is NOT durable across restarts.
	storeCfg := store.Config{
		SchemaMode:       schemaMode,
		Driver:           storageDriver,
		PostgresDSN:      storageDSN,
		RuntimeMasterKey: os.Getenv("MANAGED_AGENTS_VAULT_MASTER_KEY"),
		MaxOpenConns:     storageMaxOpenConns,
		MaxIdleConns:     storageMaxIdleConns,
		ConnMaxLifetime:  storageConnMaxLifetime,
		Retention: store.RetentionConfig{
			SessionEvents:    retentionSessionEvents,
			Snapshots:        retentionSnapshots,
			ContextSnapshots: retentionContexts,
			Metrics:          retentionMetrics,
			BusQueue:         retentionBusQueue,
			BusLog:           retentionBusLog,
			AsyncTools:       retentionAsyncTools,
			SandboxSnapshots: retentionSandboxSnaps,
			Tasks:            retentionTasks,
		},
	}
	runtimeStore, err := store.Open(context.Background(), storeCfg)
	if err != nil {
		logger.Error(err, "unable to open runtime store", "driver", storageDriver)
		os.Exit(1)
	}
	defer runtimeStore.Close()
	if migrateOnly {
		if enableProduct && productDSN != "" {
			if err = product.MigrateSchema(context.Background(), productDSN); err != nil {
				logger.Error(err, "unable to migrate product schema")
				os.Exit(1)
			}
		}
		logger.Info("control plane schema migration complete")
		return
	}
	if storageDriver == store.DriverMemory {
		logger.Info("WARNING: using the in-memory storage driver -- session, event, and team data will NOT survive a restart. Use --storage-driver=postgres for production deployments.")
	}

	// Managed Agents control plane. Owns the `cp` schema and the console
	// facing /api/* surface; mounted on the shared REST server below.
	var productSrv *product.Server
	switch {
	case !enableProduct:
	case productDSN == "":
		logger.Info("Managed Agents control plane not mounted: no --product-dsn configured")
	default:
		productSrv, err = product.Open(context.Background(), product.Config{
			SchemaMode:            schemaMode,
			LocalDev:              localDev,
			DSN:                   productDSN,
			JWTSecret:             productJWTSecret,
			InternalToken:         productToken,
			WorkspaceRoot:         workspaceRoot,
			SeedUsers:             seedUsers,
			BootstrapAdmin:        os.Getenv("CONTROL_PLANE_BOOTSTRAP_ADMIN"),
			BootstrapPassword:     os.Getenv("CONTROL_PLANE_BOOTSTRAP_PASSWORD"),
			AllowLocalEnvironment: allowLocalEnvironment,
			DataURL:               os.Getenv("MANAGED_AGENTS_AGENT_HARNESS_RUNTIME_URL"),
			AgentServiceURL:       agentServiceURL,
			VaultMasterKey:        os.Getenv("MANAGED_AGENTS_VAULT_MASTER_KEY"),
			OAuthPublicURL:        os.Getenv("MANAGED_AGENTS_OAUTH_PUBLIC_URL"),
		})
		if err != nil {
			logger.Error(err, "unable to open the Managed Agents control plane")
			os.Exit(1)
		}
		defer productSrv.Close()
		logger.Info("Managed Agents control plane enabled", "workspaceRoot", workspaceRoot, "staticDir", staticDir,
			"allowLocalEnvironment", allowLocalEnvironment)
	}

	// Kubernetes is optional: without a reachable cluster control-plane still serves
	// the Managed Agents API, the console, and the store-backed session views,
	// but no CRD-backed resources or reconcilers.
	var mgr ctrl.Manager
	var restCfg *rest.Config
	var kubeErr error
	if enableKubernetes {
		restCfg, kubeErr = ctrl.GetConfig()
	} else {
		kubeErr = fmt.Errorf("disabled via --enable-kubernetes=false")
	}
	if kubeErr != nil {
		logger.Info("running without controllers or CRD-backed APIs", "reason", kubeErr.Error())
	} else {
		mgr, err = ctrl.NewManager(restCfg, ctrl.Options{
			Scheme:                 scheme,
			Metrics:                metricsserver.Options{BindAddress: metricsAddr},
			HealthProbeBindAddress: probeAddr,
			LeaderElection:         enableLeaderElection,
			LeaderElectionID:       "controlplane.managed.ma.internal",
		})
		if err != nil {
			logger.Error(err, "unable to create manager")
			os.Exit(1)
		}
	}

	// Shared components
	httpProber := prober.NewHTTPProber()
	httpProber.InternalToken = productToken
	dpRegistry := dataplane.NewRegistry()

	var runtimeProtocolServer *runtimewire.Server
	if enableRuntimeProtocol {
		runtimeProtocolServer, err = runtimewire.NewServer(runtimewire.ServerConfig{
			Addr: grpcAddr, AuthToken: productToken, TLSCert: grpcTLSCert, TLSKey: grpcTLSKey, TLSCACert: grpcTLSCA,
		})
		if err != nil {
			logger.Error(err, "unable to create Runtime Protocol gRPC server")
			os.Exit(1)
		}
		attemptTokens := &taskauth.Manager{Secret: []byte(productJWTSecret), TTL: time.Hour}
		sessionSink := &controller.SessionEventSink{Store: runtimeStore, AttemptTokens: attemptTokens}
		if mgr != nil {
			sessionSink.Client = mgr.GetClient()
		}
		runtimeProtocolServer.SetIdentityValidator(func(ctx context.Context, meta *runtimewire.UpstreamMeta, credential string, trusted bool) error {
			agentID, parseErr := uuid.Parse(meta.GetAgentId())
			if parseErr != nil {
				return store.ErrForbidden
			}
			bindingID, parseErr := uuid.Parse(meta.GetBindingId())
			if parseErr != nil {
				return store.ErrForbidden
			}
			var credentialHash []byte
			if credential != "" && !trusted {
				digest := sha256.Sum256([]byte(credential))
				credentialHash = digest[:]
			}
			_, validateErr := runtimeStore.AgentCatalog().ValidateInstanceClaim(ctx, store.AgentInstanceClaim{
				Tenant: meta.GetTenant(), Namespace: meta.GetNamespace(), AgentID: agentID, BindingID: bindingID,
				AgentKey: meta.GetAgentKey(), InstanceKey: meta.GetInstanceKey(), Generation: meta.GetGeneration(),
				CredentialHash: credentialHash, TrustedWorkloadIdentity: trusted,
			})
			return validateErr
		})
		runtimeProtocolServer.SetEventSink(&sessionSinkAdapter{sink: sessionSink})
		runtimeProtocolServer.ConfigureHTTP(runtimeStore)
		logger.Info("RuntimeProtocol application protocol enabled", "kubernetes", mgr != nil)
	}
	if mgr != nil {
		setupKubernetes(kubeRuntime{
			mgr:                   mgr,
			logger:                logger,
			store:                 runtimeStore,
			storeCfg:              storeCfg,
			prober:                httpProber,
			registry:              dpRegistry,
			product:               productSrv,
			enableExperimental:    enableExperimental,
			enableWebhook:         enableWebhook,
			enableHostedStore:     enableHostedStore,
			enableRuntimeWorkers:  enableRuntimeWorkers,
			runtimeProtocolServer: runtimeProtocolServer,
			taskSweepInterval:     taskSweepInterval,
			taskOrphanTimeout:     taskOrphanTimeout,
		})
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// Handle shutdown signals
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-sigCh
		logger.Info("received shutdown signal")
		cancel()
	}()

	if enableRuntimeWorkers {
		// Self-registration poller: always runs so standalone (no K8s) fleets
		// still get session snapshots into the runtime store.
		go (&dataplane.Poller{
			Registry: dpRegistry,
			Store:    runtimeStore,
			Prober:   httpProber,
			Interval: 15 * time.Second,
		}).Run(ctx)
		logger.Info("data plane self-registration poller started")

	}

	collaborationEvents := realtime.NewHub()

	go func() {
		worker := &automation.Worker{Service: &automation.Service{Store: runtimeStore}, Interval: 2 * time.Second, Batch: 100}
		if err := worker.Start(ctx); err != nil {
			logger.Error(err, "automation worker stopped")
		}
	}()
	logger.Info("automation worker started", "interval", 2*time.Second)

	// Start the Runtime Protocol gRPC server.
	// Multi-replica note: the gRPC server runs on ALL replicas, not just the
	// leader. Each replica accepts data plane connections and pushes config to
	// its own connections via the local informer cache. Controller reconcile
	// loops remain leader-gated via the manager's leader election.
	if runtimeProtocolServer != nil {
		go func() {
			logger.Info("starting Runtime Protocol gRPC server", "addr", grpcAddr)
			if err := runtimeProtocolServer.Start(); err != nil {
				logger.Error(err, "Runtime Protocol gRPC server error")
			}
		}()
		go func() {
			<-ctx.Done()
			runtimeProtocolServer.Stop()
		}()
	}

	// The private listener also accepts service-to-service calls. Deployments
	// route public management and Console traffic through Gateway to the public listener.
	var artifactProvider artifact.Provider
	if envBool("MANAGED_AGENTS_USER_FILES_ENABLED", true) {
		artifactProvider = &artifact.LocalProvider{Root: artifactRoot}
	}
	var agentServiceClient *agentservice.Client
	if enableRuntimeWorkers {
		agentServiceClient, err = agentservice.NewClient(agentServiceURL, productToken)
		if err != nil {
			logger.Error(err, "unable to configure Agent Service execution client")
			os.Exit(1)
		}
		defer agentServiceClient.Close()
	}

	apiOpts := httpapi.ServerOptions{
		LocalDev:                 localDev,
		AgentServiceRuntime:      enableRuntimeWorkers,
		AgentServiceClient:       agentServiceClient,
		DisableExecutionWorkers:  !enableRuntimeWorkers,
		ExecutionSlots:           executionSlots,
		ServiceEventRetention:    serviceEventRetention,
		Store:                    runtimeStore,
		Prober:                   httpProber,
		Addr:                     httpAddr,
		Experimental:             enableExperimental,
		AuthToken:                apiAuthToken,
		TLSCertFile:              apiTLSCert,
		TLSKeyFile:               apiTLSKey,
		Product:                  productSrv,
		StaticDir:                staticDir,
		Registry:                 dpRegistry,
		InternalToken:            productToken,
		TaskTokenSecret:          productJWTSecret,
		EndpointCredentialSecret: envOr("CONTROL_PLANE_ENDPOINT_CREDENTIAL_KEY", productJWTSecret),
		HostedStore:              enableHostedStore,
		ArtifactProvider:         artifactProvider,
		CollaborationEvents:      collaborationEvents,
		Features: features.Gates{
			RuntimeHost: enableRuntimeHost,
		},
		ScopeMode:        scopeMode,
		DefaultTenant:    defaultTenant,
		DefaultNamespace: defaultNamespace,
	}
	if mgr != nil {
		apiOpts.Client = mgr.GetClient()
	}
	if runtimeProtocolServer != nil {
		// Session commands prefer live RuntimeProtocol streams; instance inventory is
		// served from the RuntimeProtocol connection registry.
		apiOpts.RuntimeProtocolCommands = runtimeProtocolServer.Distributor()
		apiOpts.RuntimeProtocolInventory = runtimeProtocolServer
	}
	if enableKubeAuth && restCfg != nil {
		kubeClient, err := kubernetes.NewForConfig(restCfg)
		if err != nil {
			logger.Error(err, "unable to create Kubernetes clientset for API auth")
			os.Exit(1)
		}
		apiOpts.KubeClient = kubeClient
	}

	apiServer := httpapi.NewServer(apiOpts)
	if productSrv != nil && os.Getenv("MANAGED_DURABLE_MQ_ENDPOINT") != "" {
		go policychanges.Relay(ctx, productToken, apiServer, productSrv.PolicyChanges(), runtimeStore.PolicyChanges())
		go policychanges.ConsumeSessions(ctx, productToken, productSrv.ApplySessionIndex)
	}
	if bind := os.Getenv("CONTROL_PLANE_PUBLIC_BIND"); bind != "" {
		if err := apiServer.EnablePublicHTTP(bind, envBool("MANAGED_AGENTS_USER_FILES_ENABLED", true)); err != nil {
			logger.Error(err, "cannot configure public platform listener")
			os.Exit(1)
		}
		logger.Info("serving console and management API", "addr", bind)
	}
	if enableRuntimeWorkers {
		done := make(chan struct{})
		go func() {
			defer close(done)
			if err := apiServer.RunExecutionWorkers(ctx, executionSlots, workerBatch, runtimeSweepInterval, runtimeOfflineTimeout); err != nil {
				logger.Error(err, "integrated execution workers stopped")
				cancel()
			}
		}()
		defer func() {
			cancel()
			<-done
		}()
	}

	if ops := apiServer.SessionOps(); enableRuntimeWorkers && ops != nil && runtimeStore != nil {
		go (&sessionops.QueueWorker{
			Router:   ops,
			Store:    runtimeStore,
			Interval: 3 * time.Second,
			Batch:    20,
		}).Run(ctx)
		logger.Info("session command queue worker started")
	}

	// Without a manager the REST server is the only long-running component,
	// so it runs in the foreground.
	if mgr == nil {
		logger.Info("starting REST API server", "addr", httpAddr, "kubernetes", false,
			"product", productSrv != nil, "tls", apiTLSCert != "")
		if err := apiServer.Start(ctx); err != nil {
			logger.Error(err, "REST API server error")
			os.Exit(1)
		}
		return
	}

	go func() {
		logger.Info("starting REST API server", "addr", httpAddr, "experimental", enableExperimental,
			"product", productSrv != nil, "tls", apiTLSCert != "", "kubeAuth", enableKubeAuth)
		if err := apiServer.Start(ctx); err != nil {
			logger.Error(err, "REST API server error")
			cancel()
		}
	}()

	// Start controller manager (blocking)
	logger.Info("starting controller manager")
	if err := mgr.Start(ctx); err != nil {
		logger.Error(err, "controller manager error")
		os.Exit(1)
	}
}

// kubeRuntime carries everything the Kubernetes-dependent wiring needs.
type kubeRuntime struct {
	mgr                   ctrl.Manager
	logger                logr.Logger
	store                 store.Store
	storeCfg              store.Config
	prober                prober.DataPlaneProber
	registry              *dataplane.Registry
	product               *product.Server
	enableExperimental    bool
	enableWebhook         bool
	enableHostedStore     bool
	enableRuntimeWorkers  bool
	runtimeProtocolServer *runtimewire.Server
	taskSweepInterval     time.Duration
	taskOrphanTimeout     time.Duration
}

// setupKubernetes registers the reconcilers, config delivery, admission
// webhooks, and health checks that require a cluster connection. Application
// RuntimeProtocol is constructed by main and passed in only for Kubernetes config watches.
func setupKubernetes(k kubeRuntime) {
	mgr, logger, runtimeStore, httpProber := k.mgr, k.logger, k.store, k.prober

	// Build RuntimeProtocol server for data plane coordination.
	// Created early so core controllers can receive the distributor.
	var dist controller.ConfigDistributor
	if k.runtimeProtocolServer != nil {
		dist = &distributorAdapter{dist: k.runtimeProtocolServer.Distributor()}
	}

	enableExperimental := k.enableExperimental
	enableWebhook := k.enableWebhook
	storeCfg := k.storeCfg

	// ===== v0.1 core controllers (always registered) =====
	if err := (&controller.AgentReconciler{
		Client:   mgr.GetClient(),
		Scheme:   mgr.GetScheme(),
		Prober:   httpProber,
		Store:    runtimeStore,
		Recorder: mgr.GetEventRecorderFor("agent-controller"),
	}).SetupWithManager(mgr); err != nil {
		logger.Error(err, "unable to create controller", "controller", "Agent")
		os.Exit(1)
	}

	if err := (&controller.DiscoveryReconciler{
		Client:   mgr.GetClient(),
		Scheme:   mgr.GetScheme(),
		Prober:   httpProber,
		Recorder: mgr.GetEventRecorderFor("discovery-controller"),
	}).SetupWithManager(mgr); err != nil {
		logger.Error(err, "unable to create controller", "controller", "Discovery")
		os.Exit(1)
	}

	if err := (&controller.BYOWorkloadReconciler{
		Client:   mgr.GetClient(),
		Scheme:   mgr.GetScheme(),
		Prober:   httpProber,
		Store:    runtimeStore,
		Recorder: mgr.GetEventRecorderFor("byoworkload-controller"),
	}).SetupWithManager(mgr); err != nil {
		logger.Error(err, "unable to create controller", "controller", "BYOWorkload")
		os.Exit(1)
	}

	if err := (&controller.ModelConfigReconciler{
		Client:   mgr.GetClient(),
		Scheme:   mgr.GetScheme(),
		Recorder: mgr.GetEventRecorderFor("modelconfig-controller"),
	}).SetupWithManager(mgr); err != nil {
		logger.Error(err, "unable to create controller", "controller", "ModelConfig")
		os.Exit(1)
	}

	if err := (&controller.MCPServerReconciler{
		Client:   mgr.GetClient(),
		Scheme:   mgr.GetScheme(),
		Recorder: mgr.GetEventRecorderFor("mcpserver-controller"),
	}).SetupWithManager(mgr); err != nil {
		logger.Error(err, "unable to create controller", "controller", "MCPServer")
		os.Exit(1)
	}

	if err := (&controller.SessionPollerReconciler{
		Client:   mgr.GetClient(),
		Scheme:   mgr.GetScheme(),
		Prober:   httpProber,
		Store:    runtimeStore,
		Recorder: mgr.GetEventRecorderFor("session-poller"),
	}).SetupWithManager(mgr); err != nil {
		logger.Error(err, "unable to create controller", "controller", "SessionPoller")
		os.Exit(1)
	}

	// RetentionWorker purges historical session/event/metric rows on a
	// schedule. Runs only on the leader. Registered unconditionally since the
	// runtime store is always configured (memory or postgres).
	if err := mgr.Add(&controller.RetentionWorker{
		Store:     runtimeStore,
		Retention: storeCfg.Retention,
	}); err != nil {
		logger.Error(err, "unable to add retention worker")
		os.Exit(1)
	}

	if k.enableHostedStore && k.enableRuntimeWorkers {
		if err := mgr.Add(&controller.TaskSweepWorker{
			Store:         runtimeStore,
			Interval:      k.taskSweepInterval,
			OrphanTimeout: k.taskOrphanTimeout,
			OnSwept:       httpapi.AddDPTasksSwept,
		}); err != nil {
			logger.Error(err, "unable to add task sweep worker")
			os.Exit(1)
		}
	}

	// ===== Config delivery (GA) =====
	// ConfigPushWatcher drives RuntimeProtocol config push from every replica's informer
	// cache (NOT leader-gated), so config reaches data plane connections
	// regardless of which replica owns them. This is a core GA capability and is
	// registered whenever the RuntimeProtocol server is enabled, independent of experimental.
	if dist != nil {
		if err := mgr.Add(&controller.ConfigPushWatcher{
			Client: mgr.GetClient(),
			Cache:  mgr.GetCache(),
			Dist:   dist,
		}); err != nil {
			logger.Error(err, "unable to add config push watcher")
			os.Exit(1)
		}
		logger.Info("RuntimeProtocol config delivery enabled (agent/model/tool/skill hot-reload)")
	}

	// ===== Experimental controllers (gated) =====
	// Sandbox remains experimental.
	if enableExperimental {
		logger.Info("experimental features enabled (SandboxBroker)")

		if err := (&controller.SandboxBrokerReconciler{
			Client:   mgr.GetClient(),
			Scheme:   mgr.GetScheme(),
			Recorder: mgr.GetEventRecorderFor("sandboxbroker-controller"),
		}).SetupWithManager(mgr); err != nil {
			logger.Error(err, "unable to create controller", "controller", "SandboxBroker")
			os.Exit(1)
		}
	}

	// ===== Admission webhooks (gated; requires serving certs) =====
	if enableWebhook {
		decoder := admission.NewDecoder(mgr.GetScheme())
		mgr.GetWebhookServer().Register("/validate-managed-ma-internal-v1alpha1-agent",
			&admission.Webhook{Handler: discovery.NewAgentValidator(decoder)})
		mgr.GetWebhookServer().Register("/mutate-managed-ma-internal-v1alpha1-agent",
			&admission.Webhook{Handler: discovery.NewAgentDefaulter(decoder)})
		mgr.GetWebhookServer().Register("/validate-managed-ma-internal-v1alpha1-modelconfig",
			&admission.Webhook{Handler: discovery.NewModelConfigValidator(decoder)})
		mgr.GetWebhookServer().Register("/validate-managed-ma-internal-v1alpha1-mcpserver",
			&admission.Webhook{Handler: discovery.NewMCPServerValidator(decoder)})
		logger.Info("admission webhooks registered")
	}

	// Health checks
	if err := mgr.AddHealthzCheck("healthz", healthz.Ping); err != nil {
		logger.Error(err, "unable to set up health check")
		os.Exit(1)
	}
	if err := mgr.AddReadyzCheck("readyz", healthz.Ping); err != nil {
		logger.Error(err, "unable to set up ready check")
		os.Exit(1)
	}
	if err := mgr.AddReadyzCheck("storage", func(req *http.Request) error {
		return runtimeStore.Ping(req.Context())
	}); err != nil {
		logger.Error(err, "unable to set up storage ready check")
		os.Exit(1)
	}
}

// probeSelf calls /healthz on the local REST listener so container runtimes
// can health check a distroless image without a shell.
func probeSelf(addr string) error {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("healthcheck: bad bind address %q: %w", addr, err)
	}
	if host == "" || host == "0.0.0.0" || host == "::" {
		host = "127.0.0.1"
	}
	client := &http.Client{Timeout: 3 * time.Second}
	resp, err := client.Get("http://" + net.JoinHostPort(host, port) + "/healthz")
	if err != nil {
		return fmt.Errorf("healthcheck: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("healthcheck: status %d", resp.StatusCode)
	}
	return nil
}

func envOr(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func envBool(key string, fallback bool) bool {
	v := os.Getenv(key)
	if v == "" {
		return fallback
	}
	b, err := strconv.ParseBool(v)
	if err != nil {
		return fallback
	}
	return b
}
