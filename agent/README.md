# helios-agent

The deployment agent of the **Helios Runner**, the way Helios deploys. It runs inside the private
network, polls Helios for deployment jobs, validates each job against its local allow-list
(`environments` in `config.yaml`), validates the playbook location sent with the job (repository, branch, path) against the repository configured for the environment, brings its clone of that playbook repository up to date, obtains
a short-lived Vault token (AppRole, optional: without a `vault` section no token is requested), runs
`ansible-playbook` without a shell with the token (if any) only in its process environment, streams the output to Helios, revokes the token and reports
`DEPLOYMENT_SUCCESS`, `FAILED` or `CANCELLED`.

Ansible is expected in a Python venv on the agent host and found through the `PATH` of the systemd
unit; see the section "Ansible on the agent host" of the guide below.

Installation, configuration and operation are described in the operator guide
[`docs/admin/agents.rst`](../docs/admin/agents.rst); the design is in
[`docs/design/agent-deployment/system-design.md`](../docs/design/agent-deployment/system-design.md).

## Layout

| Path | Purpose |
|---|---|
| `cmd/helios-agent` | Start-up, registration on first run, signal handling |
| `internal/config` | Load and validate `config.yaml` (unknown keys rejected, old keys rejected with a migration message, all paths stay inside the clone) |
| `internal/playbooks` | Clone or update the playbook repository under `repositories_dir/<owner>/<name>` with `git` (fetch, checkout of `origin/<branch>`, revision) |
| `internal/vault` | AppRole login and `revoke-self` against Vault (standard library only) |
| `internal/api` | HTTP client for `/api/agent/**` |
| `internal/runner` | Run `ansible-playbook` in its own process group, stream output, timeout/cancel; bounded log buffer |
| `internal/loop` | Poll, validate, prepare (repository, Vault token), run serially, log batches and heartbeats (every 5 s without output, so a cancel arrives within about 5 s), cancel, revoke, buffered status re-send |
| `config.example.yaml` | Annotated example configuration |
| `packaging/helios-agent@.service` | systemd template unit, one Helios Runner per project (`helios-agent@<project>`, user `helios-agent-<project>`, config `/etc/helios-agent/<project>/config.yaml`); recommended |
| `packaging/helios-agent.service` | systemd unit for a single runner on a VM (simple setups) |

The only third-party dependency is `gopkg.in/yaml.v3`.

## Development

```bash
cd agent
go vet ./...
go test -race ./...
go run ./cmd/helios-agent -config config.yaml
```

Tests use `httptest` as a fake Helios and a fake Vault, temporary Git repositories (the real `git`
must be installed) and a fake `ansible-playbook` shell script; no Ansible, Vault or Helios
installation is needed. `internal/loop/integration_test.go` runs whole jobs through real `git`, the
real runner, the fake Vault and the fake playbook (success, cancel, timeout, repository failure).

Build the static Linux binaries as CI does:

```bash
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o dist/helios-agent-linux-amd64 ./cmd/helios-agent
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o dist/helios-agent-linux-arm64 ./cmd/helios-agent
```

The workflow `.github/workflows/agent.yml` runs vet and tests, builds both binaries and attaches them
to published releases.
