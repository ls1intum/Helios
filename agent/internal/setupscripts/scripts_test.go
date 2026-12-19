package setupscripts

import (
	"bytes"
	"crypto/sha256"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"syscall"
	"testing"
	"time"

	"helios-agent/internal/config"
)

const (
	enrollmentToken = "enr-Sup3rSecretEnrollment"
	githubToken     = "ghp_Sup3rSecretGitHub"
)

var (
	scriptsDir string
	agentBin   string
)

func TestMain(m *testing.M) {
	os.Exit(runTests(m))
}

func runTests(m *testing.M) int {
	if _, err := exec.LookPath("bash"); err != nil {
		fmt.Println("skipping the setup script tests: bash not found")
		return 0
	}
	dir, err := filepath.Abs(filepath.Join("..", "..", "packaging", "scripts"))
	if err != nil {
		panic(err)
	}
	scriptsDir = dir
	tmp, err := os.MkdirTemp("", "helios-runner-scripts-")
	if err != nil {
		panic(err)
	}
	defer os.RemoveAll(tmp)
	// The scripts validate config.yaml with the real agent (-check-config).
	goTool, err := exec.LookPath("go")
	if err != nil {
		goTool = filepath.Join(runtime.GOROOT(), "bin", "go")
	}
	agentBin = filepath.Join(tmp, "helios-agent")
	build := exec.Command(goTool, "build", "-o", agentBin, "helios-agent/cmd/helios-agent")
	build.Env = append(os.Environ(), "CGO_ENABLED=0")
	if out, err := build.CombinedOutput(); err != nil {
		fmt.Printf("building the agent failed: %v\n%s", err, out)
		return 1
	}
	return m.Run()
}

// stubs replace the system commands; each logs its argv to $STUB_LOG.
var stubs = map[string]string{
	"apt-get": ``,
	"chown":   ``,
	"id": `
if [ "$1" = -u ] && [ $# -eq 1 ]; then echo 0; exit 0; fi
if [ "$1" = -u ]; then grep -qxF "$2" "$STUB_STATE/users" 2>/dev/null && { echo 1001; exit 0; }; exit 1; fi
exit 1`,
	"useradd": `
home=""
while [ $# -gt 1 ]; do [ "$1" = --home-dir ] && home="$2"; shift; done
echo "$1" >> "$STUB_STATE/users"
mkdir -p "$HELIOS_RUNNER_ROOT$home"`,
	"systemctl": `
case "$1" in
is-active)
	state=active; [ -n "${STUB_INACTIVE:-}" ] && state=inactive
	[ "$2" = --quiet ] || echo "$state"
	[ "$state" = active ] ;;
list-units) exit 0 ;;
restart)
	project="${2#helios-agent@}"
	dropin="$HELIOS_RUNNER_ROOT/etc/systemd/system/$2.service.d/helios-runner-enrollment.conf"
	if [ -f "$dropin" ]; then
		cat "$dropin" > "$STUB_STATE/dropin-seen"
		envfile="$(sed -n 's/^EnvironmentFile=//p' "$dropin")"
		cat "$HELIOS_RUNNER_ROOT$envfile" > "$STUB_STATE/envfile-seen"
		if [ -n "${STUB_HANG:-}" ]; then touch "$STUB_STATE/hanging"; sleep 1; fi
		if [ -z "${STUB_NO_REGISTER:-}" ]; then
			mkdir -p "$HELIOS_RUNNER_ROOT/var/lib/helios-agent-$project"
			echo agt-stub > "$HELIOS_RUNNER_ROOT/var/lib/helios-agent-$project/token"
		fi
	fi ;;
esac`,
	"journalctl": `
if [ -n "${STUB_JOURNAL_FAIL:-}" ]; then
	echo "startup error: registration failed (the enrollment token is unknown or was already used if this is HTTP 401): HTTP 401"
fi`,
	"curl": `
out=""; config=0; url=""
while [ $# -gt 0 ]; do
	case "$1" in -o) out="$2"; shift ;; --config) config=1; shift ;; -*) ;; *) url="$1" ;; esac
	shift
done
case "$url" in
https://api.github.com/*)
	[ "$config" = 1 ] && cat > "$STUB_STATE/curl-api-config"
	[ -n "$out" ] && printf '%s' "${STUB_GITHUB_BODY:-{\}}" > "$out"
	printf '%s' "${STUB_GITHUB_STATUS:-200}"; exit 0 ;;
esac
[ "$config" = 1 ] && cat > "$STUB_STATE/curl-config"
if [ -n "${STUB_REQUIREMENTS:-}" ]; then echo "collections: []" > "$out"; printf 200; else printf 404; fi`,
	"runuser": `
while [ $# -gt 0 ] && [ "$1" != -- ]; do shift; done
shift
exec "$@"`,
	"ssh-keygen": `
f=""; c=""
while [ $# -gt 0 ]; do case "$1" in -f) f="$2"; shift ;; -C) c="$2"; shift ;; esac; shift; done
echo PRIVATE > "$f"
echo "ssh-ed25519 AAAAC3stub$(basename "$f") $c" > "$f.pub"`,
	"ssh": `
for a in "$@"; do host="$prev"; prev="$a"; done
case " ${STUB_SSH_FAIL:-} " in *" $host "*) echo "Permission denied (publickey)." >&2; exit 255 ;; esac`,
	"pgrep": `[ -n "${STUB_DEPLOYING:-}" ]`,
	"python3": `
if [ "$1" = -m ] && [ "$2" = venv ]; then
	mkdir -p "$3/bin"
	printf '#!/bin/bash\necho "pip $*" >> "$STUB_LOG"\ntouch "$(dirname "$0")/ansible-playbook"; chmod +x "$(dirname "$0")/ansible-playbook"\n' > "$3/bin/pip"
	printf '#!/bin/bash\necho "ansible-galaxy $*" >> "$STUB_LOG"\n' > "$3/bin/ansible-galaxy"
	printf '#!/bin/bash\n' > "$3/bin/python"
	chmod +x "$3/bin/pip" "$3/bin/ansible-galaxy" "$3/bin/python"
fi`,
}

type env struct {
	t     *testing.T
	root  string
	stubs string
	state string
	log   string
	extra []string
}

func newEnv(t *testing.T) *env {
	t.Helper()
	base := t.TempDir()
	e := &env{t: t, root: filepath.Join(base, "root"), stubs: filepath.Join(base, "stubs"),
		state: filepath.Join(base, "state"), log: filepath.Join(base, "stub.log")}
	for _, d := range []string{e.root, e.stubs, e.state} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	for name, body := range stubs {
		script := "#!/bin/bash\n{ printf '%s' " + name + "; printf ' %s' \"$@\"; echo; } >> \"$STUB_LOG\"\n" + body + "\n"
		if err := os.WriteFile(filepath.Join(e.stubs, name), []byte(script), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	return e
}

// run runs a script with stdin (never a terminal) and returns its combined output and exit code.
func (e *env) run(stdin, script string, args ...string) (string, int) {
	e.t.Helper()
	cmd := exec.Command("bash", append([]string{filepath.Join(scriptsDir, script)}, args...)...)
	cmd.Env = e.environ()
	cmd.Stdin = strings.NewReader(stdin)
	var out bytes.Buffer
	cmd.Stdout = &out
	cmd.Stderr = &out
	err := cmd.Run()
	code := 0
	if exitErr, ok := err.(*exec.ExitError); ok {
		code = exitErr.ExitCode()
	} else if err != nil {
		e.t.Fatalf("running %s: %v", script, err)
	}
	return out.String(), code
}

func (e *env) environ() []string {
	return append(append(os.Environ(),
		"HELIOS_RUNNER_ROOT="+e.root,
		"PATH="+e.stubs+string(os.PathListSeparator)+os.Getenv("PATH"),
		"STUB_LOG="+e.log, "STUB_STATE="+e.state,
		"HELIOS_RUNNER_REGISTRATION_TIMEOUT=3", "HELIOS_RUNNER_SETTLE_SECONDS=0"), e.extra...)
}

func (e *env) mustRun(stdin, script string, args ...string) string {
	e.t.Helper()
	out, code := e.run(stdin, script, args...)
	if code != 0 {
		e.t.Fatalf("%s %v: exit %d\n%s", script, args, code, out)
	}
	return out
}

func (e *env) stubLog() string {
	b, _ := os.ReadFile(e.log)
	return string(b)
}

func (e *env) resetLog() { os.Remove(e.log) }

func (e *env) read(path string) string {
	e.t.Helper()
	b, err := os.ReadFile(filepath.Join(e.root, path))
	if err != nil {
		e.t.Fatal(err)
	}
	return string(b)
}

func (e *env) exists(path string) bool {
	_, err := os.Stat(filepath.Join(e.root, path))
	return err == nil
}

// snapshot lists every file under the root with its mode and content hash.
func (e *env) snapshot() string {
	e.t.Helper()
	var lines []string
	filepath.WalkDir(e.root, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, _ := d.Info()
		line := fmt.Sprintf("%s %v", strings.TrimPrefix(p, e.root), info.Mode())
		if !d.IsDir() {
			b, _ := os.ReadFile(p)
			line += fmt.Sprintf(" %x", sha256.Sum256(b))
		}
		lines = append(lines, line)
		return nil
	})
	sort.Strings(lines)
	return strings.Join(lines, "\n")
}

func (e *env) setupVM() {
	e.t.Helper()
	e.mustRun("", "helios-runner-setup-vm", "--binary", agentBin)
}

func (e *env) addProject(stdin string, args ...string) string {
	e.t.Helper()
	return e.mustRun(stdin, "helios-runner-add-project", append([]string{"--project", "artemis",
		"--helios-url", "https://helios.example.org/", "--repository", "ls1intum/artemis-ansible"}, args...)...)
}

func (e *env) loadConfig(project string) config.Config {
	e.t.Helper()
	cfg, err := config.Load(filepath.Join(e.root, "etc/helios-agent", project, "config.yaml"))
	if err != nil {
		e.t.Fatalf("the agent rejects the generated config: %v", err)
	}
	return cfg
}

func assertContains(t *testing.T, what, s string, wants ...string) {
	t.Helper()
	for _, want := range wants {
		if !strings.Contains(s, want) {
			t.Errorf("%s does not contain %q:\n%s", what, want, s)
		}
	}
}

func assertNotContains(t *testing.T, what, s string, unwanted ...string) {
	t.Helper()
	for _, u := range unwanted {
		if strings.Contains(s, u) {
			t.Errorf("%s contains %q:\n%s", what, u, s)
		}
	}
}

func TestSetupVM_dryRunChangesNothing(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	out := e.mustRun("", "helios-runner-setup-vm", "--binary", agentBin, "--dry-run")
	if snap := e.snapshot(); snap != " drwxr-xr-x" {
		t.Errorf("dry run changed files:\n%s", snap)
	}
	if log := e.stubLog(); log != "" {
		t.Errorf("dry run ran system commands:\n%s", log)
	}
	assertContains(t, "output", out,
		"[dry-run] env DEBIAN_FRONTEND=noninteractive apt-get install -y git python3-venv openssh-client curl",
		"[dry-run] python3 -m venv", "/usr/local/bin/helios-agent",
		"| Environment=PATH=/opt/helios-agent/venv/bin:/usr/bin:/bin",
		"helios-runner-add-environment", "Dry run: nothing was changed.")
}

func TestSetupVM_installsAndIsIdempotent(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	out := e.mustRun("", "helios-runner-setup-vm", "--binary", agentBin)
	assertContains(t, "output", out, "The VM is ready: helios-agent dev")
	assertContains(t, "stub log", e.stubLog(), "apt-get install -y git python3-venv openssh-client curl",
		"python3 -m venv "+e.root+"/opt/helios-agent/venv", "pip install ansible", "systemctl daemon-reload",
		"chown root:root "+e.root+"/etc/helios-agent")

	unit := e.read("etc/systemd/system/helios-agent@.service")
	assertContains(t, "unit", unit, "\nEnvironment=PATH=/opt/helios-agent/venv/bin:/usr/bin:/bin\n",
		"ExecStart=/usr/local/bin/helios-agent -config /etc/helios-agent/%i/config.yaml")
	assertNotContains(t, "unit", unit, "#Environment=PATH")
	for path, mode := range map[string]fs.FileMode{
		"usr/local/bin/helios-agent":                   0o755,
		"usr/local/sbin/helios-runner-setup-vm":        0o755,
		"usr/local/sbin/helios-runner-add-project":     0o755,
		"usr/local/sbin/helios-runner-add-environment": 0o755,
		"usr/local/sbin/helios-runner-common.sh":       0o644,
		"etc/helios-agent":                             fs.ModeDir | 0o755,
	} {
		info, err := os.Stat(filepath.Join(e.root, path))
		if err != nil {
			t.Fatal(err)
		}
		if info.Mode() != mode {
			t.Errorf("%s has mode %v, want %v", path, info.Mode(), mode)
		}
	}

	before := e.snapshot()
	e.resetLog()
	out = e.mustRun("", "helios-runner-setup-vm", "--binary", agentBin)
	assertContains(t, "output of the second run", out, "/usr/local/bin/helios-agent is up to date",
		"helios-agent@.service is up to date", "venv /opt/helios-agent/venv exists")
	assertNotContains(t, "stub log of the second run", e.stubLog(), "python3 -m venv", "pip install", "daemon-reload")
	if after := e.snapshot(); after != before {
		t.Errorf("second run changed files:\nbefore:\n%s\nafter:\n%s", before, after)
	}
}

func TestSetupVM_rejectsMissingBinary(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	out, code := e.run("", "helios-runner-setup-vm", "--binary", filepath.Join(t.TempDir(), "nope"))
	if code == 0 || !strings.Contains(out, "binary not found") {
		t.Fatalf("exit %d, output %q", code, out)
	}
}

const wantProjectConfig = `# Helios Runner of the project artemis, written by helios-runner-add-project.
# Add environments with: sudo helios-runner-add-environment --project artemis ...
# (keep environments the last key of this file so that the script can add to it).
helios_url: "https://helios.example.org"
token_file: "/var/lib/helios-agent-artemis/token"
poll_interval: "5s"
repositories_dir: "/var/lib/helios-agent-artemis/repositories"
environments: {}
`

func TestAddProject_registersPrivateProjectWithoutLeakingTokens(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.resetLog()
	e.extra = []string{"STUB_REQUIREMENTS=1"}
	out := e.addProject(enrollmentToken+"\n"+githubToken+"\n", "--private", "--branch", "release/1.0")

	assertContains(t, "output", out, "Helios Runner artemis is registered and running — tell the project admin")
	if got := e.read("etc/helios-agent/artemis/config.yaml"); got != wantProjectConfig {
		t.Errorf("config.yaml:\n%s\nwant:\n%s", got, wantProjectConfig)
	}
	cfg := e.loadConfig("artemis")
	if cfg.HeliosURL != "https://helios.example.org" || cfg.TokenFile != "/var/lib/helios-agent-artemis/token" ||
		cfg.RepositoriesDir != "/var/lib/helios-agent-artemis/repositories" || len(cfg.Environments) != 0 {
		t.Errorf("loaded config = %+v", cfg)
	}
	if got := e.read("etc/helios-agent/artemis/github-token"); got != githubToken+"\n" {
		t.Errorf("github-token = %q", got)
	}
	if got := e.read("etc/helios-agent/artemis/repository"); got != "ls1intum/artemis-ansible\n" {
		t.Errorf("repository = %q", got)
	}
	for path, mode := range map[string]fs.FileMode{
		"etc/helios-agent/artemis":              fs.ModeDir | 0o750,
		"etc/helios-agent/artemis/config.yaml":  0o640,
		"etc/helios-agent/artemis/github-token": 0o640,
		"var/lib/helios-agent-artemis":          fs.ModeDir | 0o700,
	} {
		info, err := os.Stat(filepath.Join(e.root, path))
		if err != nil {
			t.Fatal(err)
		}
		if info.Mode() != mode {
			t.Errorf("%s has mode %v, want %v", path, info.Mode(), mode)
		}
	}

	// The enrollment token reached the service only through a root-only environment file that the
	// drop-in references (Environment= would be visible to every user), and both are gone again.
	seen, _ := os.ReadFile(filepath.Join(e.state, "dropin-seen"))
	if string(seen) != "[Service]\nEnvironmentFile=/etc/helios-agent/artemis/enrollment.env\n" {
		t.Errorf("drop-in seen by systemctl = %q", seen)
	}
	envFile, _ := os.ReadFile(filepath.Join(e.state, "envfile-seen"))
	if string(envFile) != "HELIOS_ENROLLMENT_TOKEN="+enrollmentToken+"\n" {
		t.Errorf("environment file seen by systemctl = %q", envFile)
	}
	if e.exists("etc/systemd/system/helios-agent@artemis.service.d") || e.exists("etc/helios-agent/artemis/enrollment.env") {
		t.Error("the enrollment drop-in or environment file was not removed")
	}
	assertContains(t, "stub log", e.stubLog(), "chown root:root "+e.root+"/etc/helios-agent/artemis/.helios-runner.")
	apiConfig, _ := os.ReadFile(filepath.Join(e.state, "curl-api-config"))
	assertContains(t, "curl config of the access check", string(apiConfig), "Authorization: token "+githubToken)
	// The GitHub token reached curl on stdin only.
	curlConfig, _ := os.ReadFile(filepath.Join(e.state, "curl-config"))
	assertContains(t, "curl config", string(curlConfig), "Authorization: token "+githubToken)

	log := e.stubLog()
	assertContains(t, "stub log", log,
		"useradd --system --home-dir /var/lib/helios-agent-artemis --create-home --user-group --shell /usr/sbin/nologin helios-agent-artemis",
		"chown root:helios-agent-artemis "+e.root+"/etc/helios-agent/artemis",
		"https://raw.githubusercontent.com/ls1intum/artemis-ansible/release/1.0/requirements.yml",
		"runuser -u helios-agent-artemis -- env HOME=/var/lib/helios-agent-artemis "+e.root+"/opt/helios-agent/venv/bin/ansible-galaxy install -r",
		"systemctl enable helios-agent@artemis", "systemctl restart helios-agent@artemis",
		"journalctl -u helios-agent@artemis")
	assertNotContains(t, "output", out, enrollmentToken, githubToken)
	assertNotContains(t, "argv of the system commands", log, enrollmentToken, githubToken)

	// Again, without any input: nothing to enroll, nothing changes.
	before := e.snapshot()
	e.resetLog()
	out = e.addProject("", "--private", "--branch", "release/1.0")
	assertContains(t, "output of the second run", out, "already registered", "config.yaml exists; kept", "user helios-agent-artemis exists")
	assertNotContains(t, "stub log of the second run", e.stubLog(), "useradd", "systemctl restart")
	assertNotContains(t, "output of the second run", out, enrollmentToken, githubToken)
	if after := e.snapshot(); after != before {
		t.Errorf("second run changed files:\nbefore:\n%s\nafter:\n%s", before, after)
	}

	// The private repository's token file is used for its environments.
	e.mustRun("", "helios-runner-add-environment", "--project", "artemis", "--environment", "staging1",
		"--inventory-group", "staging1_nodes", "--host", "node1.example.org", "--ssh-user", "deploy")
	if got := e.loadConfig("artemis").Environments["staging1"].GitHubTokenFile; got != "/etc/helios-agent/artemis/github-token" {
		t.Errorf("GitHubTokenFile = %q", got)
	}
}

func TestAddProject_publicWithoutRequirements(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	out := e.addProject(enrollmentToken + "\n")
	assertContains(t, "output", out, "note: no requirements.yml in ls1intum/artemis-ansible on main")
	assertNotContains(t, "stub log", e.stubLog(), "ansible-galaxy")
	if e.exists("etc/helios-agent/artemis/github-token") {
		t.Error("a public project must not get a GitHub token file")
	}
	if _, err := os.Stat(filepath.Join(e.state, "curl-config")); err == nil {
		t.Error("curl got a config with a token for a public repository")
	}
}

func TestAddProject_otherValuesForAnExistingProjectAreRefused(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")
	out, code := e.run("", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://other.example.org", "--repository", "ls1intum/artemis-ansible")
	if code == 0 || !strings.Contains(out, "has helios_url 'https://helios.example.org'") {
		t.Errorf("other URL: exit %d, output %q", code, out)
	}
	out, code = e.run("", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://helios.example.org", "--repository", "ls1intum/other")
	if code == 0 || !strings.Contains(out, "a runner serves one repository") {
		t.Errorf("other repository: exit %d, output %q", code, out)
	}
}

func TestAddProject_failedRegistration(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.extra = []string{"STUB_NO_REGISTER=1", "STUB_JOURNAL_FAIL=1"}
	out, code := e.run(enrollmentToken+"\n", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://helios.example.org", "--repository", "ls1intum/artemis-ansible")
	if code == 0 {
		t.Fatalf("expected a failure, got:\n%s", out)
	}
	assertContains(t, "output", out, "the registration of helios-agent@artemis failed", "HTTP 401")
	assertNotContains(t, "output", out, enrollmentToken, "is registered and running")
	if e.exists("etc/systemd/system/helios-agent@artemis.service.d/helios-runner-enrollment.conf") || e.exists("etc/helios-agent/artemis/enrollment.env") {
		t.Error("the enrollment drop-in or environment file was left behind")
	}
	assertContains(t, "stub log", e.stubLog(), "systemctl disable --now helios-agent@artemis")

	// Without any log line, the wait is bounded.
	e = newEnv(t)
	e.setupVM()
	e.extra = []string{"STUB_NO_REGISTER=1"}
	out, code = e.run(enrollmentToken+"\n", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://helios.example.org", "--repository", "ls1intum/artemis-ansible")
	if code == 0 || !strings.Contains(out, "no registration within 3s") {
		t.Fatalf("exit %d, output:\n%s", code, out)
	}
	if e.exists("etc/systemd/system/helios-agent@artemis.service.d") || e.exists("etc/helios-agent/artemis/enrollment.env") {
		t.Error("the enrollment drop-in or environment file was left behind")
	}
	assertContains(t, "stub log", e.stubLog(), "systemctl disable --now helios-agent@artemis")
}

func TestAddProject_interruptRemovesTheEnrollmentToken(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.extra = []string{"STUB_HANG=1", "STUB_NO_REGISTER=1"}
	cmd := exec.Command("bash", filepath.Join(scriptsDir, "helios-runner-add-project"), "--project", "artemis",
		"--helios-url", "https://helios.example.org", "--repository", "ls1intum/artemis-ansible")
	cmd.Env = e.environ()
	cmd.Stdin = strings.NewReader(enrollmentToken + "\n")
	var out bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &out
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 100; i++ {
		if _, err := os.Stat(filepath.Join(e.state, "hanging")); err == nil {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if !e.exists("etc/helios-agent/artemis/enrollment.env") {
		t.Fatalf("the environment file should exist while the service starts:\n%s", out.String())
	}
	cmd.Process.Signal(syscall.SIGTERM)
	err := cmd.Wait()
	if exitErr, ok := err.(*exec.ExitError); !ok || exitErr.ExitCode() != 130 {
		t.Errorf("exit: %v, want 130\n%s", err, out.String())
	}
	if e.exists("etc/helios-agent/artemis/enrollment.env") || e.exists("etc/systemd/system/helios-agent@artemis.service.d") {
		t.Error("an interrupted run left the enrollment token behind")
	}
}

func TestAddProject_wrongGitHubTokenIsNotKept(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	before := e.snapshot()
	e.extra = []string{"STUB_GITHUB_STATUS=404"}
	out, code := e.run(enrollmentToken+"\n"+githubToken+"\n", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://helios.example.org", "--repository", "ls1intum/artemis-ansible", "--private")
	if code == 0 || !strings.Contains(out, "the GitHub token cannot read ls1intum/artemis-ansible (HTTP 404: the repository does not exist") {
		t.Fatalf("exit %d, output:\n%s", code, out)
	}
	assertNotContains(t, "output", out, githubToken, enrollmentToken)
	if after := e.snapshot(); after != before {
		t.Errorf("a run with a wrong GitHub token changed files:\n%s", after)
	}

	// A stored token is kept on a 404 and on a 403 that is no credentials problem (rate limit, SSO).
	e.extra = nil
	e.addProject(enrollmentToken+"\n"+githubToken+"\n", "--private")
	for _, c := range []struct{ status, body, want string }{
		{"404", `{"message":"Not Found"}`, "the repository does not exist or the token has no read access"},
		{"403", `{"message":"API rate limit exceeded"}`, "rate limit, or the token is not authorized for the organization's SSO"},
	} {
		e.extra = []string{"STUB_GITHUB_STATUS=" + c.status, "STUB_GITHUB_BODY=" + c.body}
		out, code = e.run("", "helios-runner-add-project", "--project", "artemis",
			"--helios-url", "https://helios.example.org", "--repository", "ls1intum/artemis-ansible", "--private")
		if code == 0 || !strings.Contains(out, c.want) || !strings.Contains(out, "the stored token was kept") {
			t.Errorf("HTTP %s: exit %d, output:\n%s", c.status, code, out)
		}
		if got := e.read("etc/helios-agent/artemis/github-token"); got != githubToken+"\n" {
			t.Errorf("HTTP %s: github-token = %q, want it kept", c.status, got)
		}
	}
	// A 403 with "Bad credentials" removes it, like a 401.
	e.extra = []string{"STUB_GITHUB_STATUS=403", `STUB_GITHUB_BODY={"message":"Bad credentials"}`}
	out, code = e.run("", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://helios.example.org", "--repository", "ls1intum/artemis-ansible", "--private")
	if code == 0 || !strings.Contains(out, "bad credentials") || e.exists("etc/helios-agent/artemis/github-token") {
		t.Fatalf("403 Bad credentials: exit %d, output:\n%s", code, out)
	}
	assertNotContains(t, "output", out, githubToken)
	e.extra = nil
	e.addProject(githubToken+"\n", "--private")

	// A stored token GitHub rejects (401) is removed; --replace-github-token asks for a new one.
	e.extra = []string{"STUB_GITHUB_STATUS=401"}
	out, code = e.run("", "helios-runner-add-project", "--project", "artemis",
		"--helios-url", "https://helios.example.org/", "--repository", "ls1intum/artemis-ansible", "--private")
	if code == 0 || !strings.Contains(out, "HTTP 401") || e.exists("etc/helios-agent/artemis/github-token") {
		t.Fatalf("exit %d, token file kept: %v, output:\n%s", code, e.exists("etc/helios-agent/artemis/github-token"), out)
	}
	e.extra = nil
	e.addProject("ghp_second\n", "--private")
	if got := e.read("etc/helios-agent/artemis/github-token"); got != "ghp_second\n" {
		t.Errorf("github-token = %q", got)
	}
	e.addProject("ghp_third\n", "--private", "--replace-github-token")
	if got := e.read("etc/helios-agent/artemis/github-token"); got != "ghp_third\n" {
		t.Errorf("github-token after --replace-github-token = %q", got)
	}
	if _, code := e.run("", "helios-runner-add-project", "--project", "artemis", "--helios-url", "https://helios.example.org",
		"--repository", "ls1intum/artemis-ansible", "--replace-github-token"); code == 0 {
		t.Error("--replace-github-token without --private was accepted")
	}
}

func TestAddProject_dryRunChangesNothingAndAsksForNoToken(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	before := e.snapshot()
	e.resetLog()
	out := e.mustRun("", "helios-runner-add-project", "--project", "artemis", "--helios-url", "https://helios.example.org",
		"--repository", "ls1intum/artemis-ansible", "--private", "--dry-run")
	if after := e.snapshot(); after != before {
		t.Errorf("dry run changed files:\n%s", after)
	}
	assertNotContains(t, "stub log", e.stubLog(), "useradd", "systemctl", "curl", "chown")
	assertContains(t, "output", out,
		"[dry-run] ask for the enrollment token (hidden)", "[dry-run] ask for the GitHub token (hidden)",
		"[dry-run] useradd --system", "| helios_url: \"https://helios.example.org\"", "| environments: {}",
		"[dry-run] write "+e.root+"/etc/systemd/system/helios-agent@artemis.service.d/helios-runner-enrollment.conf",
		"[dry-run] systemctl restart helios-agent@artemis", "Dry run: nothing was changed.")
}

func TestAddProject_rejectsInvalidInputs(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	before := e.snapshot()
	valid := map[string]string{"--project": "artemis", "--helios-url": "https://helios.example.org", "--repository": "ls1intum/x"}
	cases := []struct {
		option, value, want string
	}{
		{"--project", "Artemis", "invalid project"},
		{"--project", "abcdefghijklmnopqrst", "invalid project"},
		{"--project", "art-emis", "invalid project"},
		{"--project", "", "--project is required"},
		{"--helios-url", "http://helios.example.org", "invalid Helios URL"},
		{"--helios-url", "https://helios.example.org/a b", "invalid Helios URL"},
		{"--helios-url", "https://x\"; rm -rf /", "invalid Helios URL"},
		{"--repository", "ls1intum", "invalid repository"},
		{"--repository", "ls1intum/..", "invalid repository"},
		{"--repository", "a/b/c", "invalid repository"},
		{"--branch", "-x", "invalid branch"},
		{"--branch", "a..b", "invalid branch"},
		{"--token", "enr-x", "unknown argument '--token'"},
	}
	for _, c := range cases {
		args := []string{}
		for _, o := range []string{"--project", "--helios-url", "--repository"} {
			if o != c.option {
				args = append(args, o, valid[o])
			}
		}
		if c.value != "" {
			args = append(args, c.option, c.value)
		}
		out, code := e.run(enrollmentToken+"\n", "helios-runner-add-project", args...)
		if code == 0 || !strings.Contains(out, c.want) {
			t.Errorf("%s %q: exit %d, output %q, want %q", c.option, c.value, code, out, c.want)
		}
	}
	if after := e.snapshot(); after != before {
		t.Errorf("rejected runs changed files:\n%s", after)
	}
}

func addEnvArgs(extra ...string) []string {
	return append([]string{"--project", "artemis", "--environment", "artemis-test1.artemis.cit.tum.de",
		"--inventory-group", "artemistest1", "--host", "test1.example.org", "--host", "10.0.0.7", "--ssh-user", "deploy"}, extra...)
}

func TestAddEnvironment_addsReplacesAndChecks(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")
	e.resetLog()
	out := e.mustRun("", "helios-runner-add-environment", addEnvArgs()...)

	cfg := e.loadConfig("artemis")
	want := config.EnvConfig{Repository: "ls1intum/artemis-ansible", Inventory: "hosts", InventoryGroup: "artemistest1", Timeout: 20 * 60e9}
	if got := cfg.Environments["artemis-test1.artemis.cit.tum.de"]; got != want || len(cfg.Environments) != 1 {
		t.Errorf("environments = %+v", cfg.Environments)
	}
	assertContains(t, "config.yaml", e.read("etc/helios-agent/artemis/config.yaml"), `
environments:
  "artemis-test1.artemis.cit.tum.de":
    # helios-runner hosts: 10.0.0.7 test1.example.org
    repository: "ls1intum/artemis-ansible"
    inventory: "hosts"
    inventory_group: "artemistest1"
    timeout: "20m"
`)
	ssh := "var/lib/helios-agent-artemis/.ssh/"
	for _, key := range []string{"id_test1_example_org", "id_10_0_0_7"} {
		if !e.exists(ssh+key) || !e.exists(ssh+key+".pub") {
			t.Errorf("key %s missing", key)
		}
	}
	assertContains(t, "~/.ssh/config", e.read(ssh+"config"),
		"Host test1.example.org\n  User deploy\n  IdentityFile ~/.ssh/id_test1_example_org\n  IdentitiesOnly yes\n",
		"Host 10.0.0.7\n  User deploy\n  IdentityFile ~/.ssh/id_10_0_0_7\n")
	assertContains(t, "output", out,
		"Send this to whoever manages test1.example.org (public key for the user deploy):\nssh-ed25519 AAAAC3stubid_test1_example_org artemis-runner",
		"Send this to whoever manages 10.0.0.7", "--check --project artemis")
	assertContains(t, "stub log", e.stubLog(),
		"runuser -u helios-agent-artemis -- env HOME=/var/lib/helios-agent-artemis ssh-keygen -q -t ed25519 -N  -f "+e.root+"/"+ssh+"id_10_0_0_7 -C artemis-runner",
		"systemctl restart helios-agent@artemis")

	// The same again, with the hosts in another order: nothing changes, no restart.
	before := e.snapshot()
	e.resetLog()
	out = e.mustRun("", "helios-runner-add-environment", "--project", "artemis", "--environment", "artemis-test1.artemis.cit.tum.de",
		"--inventory-group", "artemistest1", "--host", "10.0.0.7", "--host", "test1.example.org", "--host", "10.0.0.7", "--ssh-user", "deploy")
	assertContains(t, "output", out, "already configured with these values", "has an entry for test1.example.org; kept")
	assertNotContains(t, "stub log", e.stubLog(), "ssh-keygen", "systemctl")
	if after := e.snapshot(); after != before {
		t.Errorf("second run changed files:\nbefore:\n%s\nafter:\n%s", before, after)
	}

	// Other values need --replace.
	out, code := e.run("", "helios-runner-add-environment", addEnvArgs("--timeout", "45m")...)
	if code == 0 || !strings.Contains(out, "pass --replace") {
		t.Errorf("exit %d, output %q", code, out)
	}
	e.mustRun("", "helios-runner-add-environment", addEnvArgs("--timeout", "1h30m", "--inventory", "inventories/test/hosts", "--replace")...)
	e.mustRun("", "helios-runner-add-environment", "--project", "artemis", "--environment", "staging1.artemis.cit.tum.de",
		"--inventory-group", "artemis_staging1_nodes", "--host", "staging1.example.org", "--ssh-user", "deploy",
		"--repository", "LS1Intum/Other-Ansible", "--timeout", "30m")
	cfg = e.loadConfig("artemis")
	if len(cfg.Environments) != 2 {
		t.Fatalf("environments = %+v", cfg.Environments)
	}
	if got := cfg.Environments["artemis-test1.artemis.cit.tum.de"]; got.Timeout != 90*60e9 || got.Inventory != "inventories/test/hosts" {
		t.Errorf("replaced environment = %+v", got)
	}
	if got := cfg.Environments["staging1.artemis.cit.tum.de"]; got.Repository != "ls1intum/other-ansible" || got.Timeout != 30*60e9 {
		t.Errorf("second environment = %+v", got)
	}

	// --check: SSH to each recorded host, and the service.
	e.resetLog()
	out = e.mustRun("", "helios-runner-add-environment", "--check", "--project", "artemis", "--environment", "artemis-test1.artemis.cit.tum.de")
	assertContains(t, "check output", out, "OK    ssh test1.example.org", "OK    ssh 10.0.0.7", "OK    service helios-agent@artemis is active")
	assertContains(t, "stub log", e.stubLog(),
		"runuser -u helios-agent-artemis -- env HOME=/var/lib/helios-agent-artemis ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10 10.0.0.7 true")
	e.extra = []string{"STUB_SSH_FAIL=10.0.0.7", "STUB_INACTIVE=1"}
	out, code = e.run("", "helios-runner-add-environment", "--check", "--project", "artemis", "--environment", "artemis-test1.artemis.cit.tum.de")
	if code == 0 {
		t.Errorf("check with a failing host passed:\n%s", out)
	}
	assertContains(t, "check output", out, "OK    ssh test1.example.org", "FAIL  ssh 10.0.0.7", "FAIL  service helios-agent@artemis is inactive")
	out, code = e.run("", "helios-runner-add-environment", "--check", "--project", "artemis", "--environment", "unknown")
	if code == 0 || !strings.Contains(out, "environment 'unknown' is not in") {
		t.Errorf("exit %d, output %q", code, out)
	}
}

func TestAddEnvironment_restartWaitsForDeploymentAndRegistration(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")

	// A running deployment is not interrupted unless --restart-now is given.
	e.resetLog()
	e.extra = []string{"STUB_DEPLOYING=1"}
	out := e.mustRun("", "helios-runner-add-environment", addEnvArgs()...)
	assertContains(t, "output", out, "A deployment is running; restart when it has finished: sudo systemctl restart helios-agent@artemis")
	assertContains(t, "stub log", e.stubLog(), "pgrep -u helios-agent-artemis -f ansible-playbook")
	assertNotContains(t, "stub log", e.stubLog(), "systemctl restart")
	if len(e.loadConfig("artemis").Environments) != 1 {
		t.Error("the validated config was not installed")
	}
	// The suggested retry: identical arguments plus --restart-now, so the config is unchanged.
	e.resetLog()
	out = e.mustRun("", "helios-runner-add-environment", addEnvArgs("--restart-now")...)
	assertContains(t, "stub log", e.stubLog(), "systemctl restart helios-agent@artemis")
	assertContains(t, "output", out, "unchanged")
	e.resetLog()
	e.mustRun("", "helios-runner-add-environment", addEnvArgs("--timeout", "30m", "--replace", "--restart-now")...)
	assertContains(t, "stub log", e.stubLog(), "systemctl restart helios-agent@artemis")

	// A runner that never registered is not restarted.
	if err := os.Remove(filepath.Join(e.root, "var/lib/helios-agent-artemis/token")); err != nil {
		t.Fatal(err)
	}
	e.extra = nil
	e.resetLog()
	out = e.mustRun("", "helios-runner-add-environment", addEnvArgs("--timeout", "40m", "--replace")...)
	assertContains(t, "output", out, "is not registered yet", "Finish helios-runner-add-project first")
	assertNotContains(t, "stub log", e.stubLog(), "systemctl restart")
}

func TestAddEnvironment_warnsAboutAnotherSSHUser(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")
	e.mustRun("", "helios-runner-add-environment", addEnvArgs()...)
	out := e.mustRun("", "helios-runner-add-environment", "--project", "artemis", "--environment", "other",
		"--inventory-group", "other", "--host", "test1.example.org", "--ssh-user", "admin")
	assertContains(t, "output", out, "WARNING: ~/.ssh/config of helios-agent-artemis already has an entry for test1.example.org with the user deploy, not admin")
	out = e.mustRun("", "helios-runner-add-environment", "--project", "artemis", "--environment", "third",
		"--inventory-group", "third", "--host", "test1.example.org", "--ssh-user", "deploy")
	assertNotContains(t, "output", out, "WARNING")
}

func TestAddEnvironment_dryRunChangesNothing(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")
	before := e.snapshot()
	e.resetLog()
	out := e.mustRun("", "helios-runner-add-environment", addEnvArgs("--dry-run")...)
	if after := e.snapshot(); after != before {
		t.Errorf("dry run changed files:\n%s", after)
	}
	assertNotContains(t, "stub log", e.stubLog(), "ssh-keygen", "systemctl", "runuser")
	assertContains(t, "output", out, "[dry-run] runuser -u helios-agent-artemis -- env HOME=/var/lib/helios-agent-artemis ssh-keygen",
		"|   \"artemis-test1.artemis.cit.tum.de\":", "[dry-run] systemctl restart helios-agent@artemis", "Dry run: nothing was changed.")
}

func TestAddEnvironment_rejectsInvalidInputs(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")
	before := e.snapshot()
	cases := []struct {
		args []string
		want string
	}{
		{[]string{"--environment", "a b"}, "invalid environment"},
		{[]string{"--environment", `a"b`}, "invalid environment"},
		{[]string{"--inventory-group", "a b"}, "invalid inventory group"},
		{[]string{"--inventory-group", "-x"}, "invalid inventory group"},
		{[]string{"--host", "bad host"}, "invalid host"},
		{[]string{"--host", "-oProxyCommand=x"}, "invalid host"},
		{[]string{"--ssh-user", "-x"}, "invalid SSH user"},
		{[]string{"--inventory", "../hosts"}, "invalid inventory"},
		{[]string{"--inventory", "/etc/hosts"}, "invalid inventory"},
		{[]string{"--timeout", "abc"}, "invalid timeout"},
		{[]string{"--timeout", "0m"}, "invalid timeout"},
		{[]string{"--repository", "x"}, "invalid repository"},
		{[]string{"--project", "other"}, "project 'other' has no Helios Runner"},
	}
	for _, c := range cases {
		out, code := e.run("", "helios-runner-add-environment", addEnvArgs(c.args...)...)
		if code == 0 || !strings.Contains(out, c.want) {
			t.Errorf("%v: exit %d, output %q, want %q", c.args, code, out, c.want)
		}
	}
	out, code := e.run("", "helios-runner-add-environment", "--project", "artemis", "--environment", "x", "--inventory-group", "g", "--ssh-user", "u")
	if code == 0 || !strings.Contains(out, "at least one --host") {
		t.Errorf("without --host: exit %d, output %q", code, out)
	}
	if after := e.snapshot(); after != before {
		t.Errorf("rejected runs changed files:\n%s", after)
	}
}

func TestAddEnvironment_agentValidationGuardsTheConfig(t *testing.T) {
	t.Parallel()
	e := newEnv(t)
	e.setupVM()
	e.addProject(enrollmentToken + "\n")
	// A hand-edited config the agent rejects is not made worse: the script refuses to install.
	path := filepath.Join(e.root, "etc/helios-agent/artemis/config.yaml")
	broken := strings.Replace(e.read("etc/helios-agent/artemis/config.yaml"), `poll_interval: "5s"`, `poll_interval: "5s"`+"\nunknown_key: 1", 1)
	if err := os.WriteFile(path, []byte(broken), 0o640); err != nil {
		t.Fatal(err)
	}
	out, code := e.run("", "helios-runner-add-environment", addEnvArgs()...)
	if code == 0 || !strings.Contains(out, "the agent rejects the new configuration") || !strings.Contains(out, "unknown_key") {
		t.Errorf("exit %d, output %q", code, out)
	}
	if e.read("etc/helios-agent/artemis/config.yaml") != broken {
		t.Error("config.yaml was changed although the agent rejected it")
	}
}
