// Package setupscripts holds the tests of the Helios Runner setup scripts in
// packaging/scripts (helios-runner-setup-vm, helios-runner-add-project and
// helios-runner-add-environment). The tests run the scripts with bash against
// a temporary root (HELIOS_RUNNER_ROOT) and with stubs for the system commands
// first on PATH, and validate the generated config.yaml with the agent's
// config loader and a freshly built agent binary.
package setupscripts
