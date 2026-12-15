# Build and release

From the repository root:

```sh
mvn -B -ntp -T1 clean verify
python3 managed-agents/release/release.py hygiene
python3 -m unittest discover -s managed-agents/release/tests
python3 managed-agents/release/release.py --help
```

`images` builds the four Java/Go platform images. `--push` is explicit. `package`
creates installation bundles and SDK artifacts. Matching `agentscope.version`
binaries must be available to Maven. Gateway, Agent Service and Tool Worker use executable
`-exec.jar` artifacts; plain library jars remain usable by tests and composition.
The Agent Service image includes the Harness and model adapters.

[Deployment](../deploy/README.en.md) · [中文部署](../deploy/README.md)

The Java SDK coordinate is `io.ma.managed:managed-agents-client`. The Python distribution is
`managed-agents-sdk` and the DSH plugin is `@ma/managed-agents-dsh`. Configure credentials
for each registry before releasing. See [Package names and upgrades](../README.md#package-names-and-upgrades).
The database schema, table names, MQ topics and consumer groups stay unchanged.
