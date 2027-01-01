// Package config loads and validates the dws-jq configuration from the
// environment. One generic image serves every jq expression site; the
// expression and its variables are fixed at deployment by the env vars parsed
// here.
package config

import (
	"encoding/json"
	"fmt"
	"os"
	"regexp"
	"strings"
	"time"
)

// DefaultSite is the site name used when JQ_SITE is unset or empty.
const DefaultSite = "dws-jq"

const (
	defaultPort         = "8080"
	defaultTimeout      = 5 * time.Second
	defaultDaprHTTPPort = "3500"
)

var (
	variableName      = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)
	reservedVariables = map[string]bool{"secrets": true, "ENV": true, "__loc__": true}
)

// Config is the fully-resolved configuration.
type Config struct {
	// Expression is JQ_EXPRESSION exactly as configured; it is not unwrapped.
	Expression string
	// Variables is JQ_VARIABLES in declaration order, never nil.
	Variables []string
	// Timeout is the per-evaluation limit (JQ_TIMEOUT).
	Timeout time.Duration
	// SecretStore is JQ_SECRET_STORE, empty when unset. Whether it is needed
	// depends on the expression, so Load does not check it.
	SecretStore  string
	Site         string
	Port         string
	DaprHTTPPort string
	DaprAPIToken string
	// AppAPIToken is the token daprd sends with every call into this app
	// (APP_API_TOKEN), empty only when the variable is unset. Whether it is
	// needed depends on the expression, so Load does not check that.
	AppAPIToken string
	// LogFormat is DWS_LOG_FORMAT, raw.
	LogFormat string
}

// FieldError reports an invalid environment variable.
type FieldError struct {
	Name   string
	Reason string
}

func (e *FieldError) Error() string { return e.Name + ": " + e.Reason }

// Load reads configuration from the environment and validates it. Invalid
// input yields a *FieldError so the process can log it and exit non-zero.
func Load() (Config, error) {
	return load(os.LookupEnv)
}

// Names returns every environment variable Load reads, in the order it reads
// them. It is recorded from the loader itself, so it cannot drift from Load.
func Names() []string {
	var names []string
	_, _ = load(func(key string) (string, bool) {
		names = append(names, key)
		return "", false
	})
	return names
}

// load builds the Config from lookupEnv, the only way it reads a variable.
// Every name is read before anything is validated, so a recording lookup
// (Names, TestConfigContract) sees all of them whatever the values are.
func load(lookupEnv func(string) (string, bool)) (Config, error) {
	lookup := func(key string) string {
		v, _ := lookupEnv(key)
		return v
	}
	getenv := func(key, def string) string {
		if v := lookup(key); v != "" {
			return v
		}
		return def
	}
	cfg := Config{
		Expression:   lookup("JQ_EXPRESSION"),
		SecretStore:  lookup("JQ_SECRET_STORE"),
		Site:         getenv("JQ_SITE", DefaultSite),
		Port:         getenv("PORT", defaultPort),
		DaprHTTPPort: getenv("DAPR_HTTP_PORT", defaultDaprHTTPPort),
		DaprAPIToken: lookup("DAPR_API_TOKEN"),
		LogFormat:    lookup("DWS_LOG_FORMAT"),
	}
	appAPIToken, appAPITokenSet := lookupEnv("APP_API_TOKEN")
	rawVariables := lookup("JQ_VARIABLES")
	rawTimeout := lookup("JQ_TIMEOUT")

	if strings.TrimSpace(cfg.Expression) == "" {
		return Config{}, &FieldError{Name: "JQ_EXPRESSION", Reason: "is required"}
	}

	if appAPITokenSet {
		if err := checkAppAPIToken("APP_API_TOKEN", appAPIToken); err != nil {
			return Config{}, err
		}
		cfg.AppAPIToken = appAPIToken
	}

	variables, err := parseVariables("JQ_VARIABLES", rawVariables)
	if err != nil {
		return Config{}, err
	}
	cfg.Variables = variables

	cfg.Timeout, err = parseTimeout("JQ_TIMEOUT", rawTimeout, defaultTimeout)
	if err != nil {
		return Config{}, err
	}

	return cfg, nil
}

// checkAppAPIToken rejects a token that cannot work, without quoting it. A
// blank one would silently turn the check off, and HTTP drops whitespace around
// a header value, so a padded one would refuse the app's own sidecar.
func checkAppAPIToken(key, token string) error {
	switch trimmed := strings.TrimSpace(token); {
	case trimmed == "":
		return &FieldError{Name: key, Reason: "is set but blank; set a token or remove the variable"}
	case trimmed != token:
		return &FieldError{Name: key, Reason: "must not start or end with whitespace"}
	}
	return nil
}

func parseVariables(key, raw string) ([]string, error) {
	if strings.TrimSpace(raw) == "" {
		return []string{}, nil
	}
	var names []string
	if err := json.Unmarshal([]byte(raw), &names); err != nil {
		return nil, &FieldError{Name: key, Reason: fmt.Sprintf("must be a JSON array of strings: %v", err)}
	}
	if names == nil {
		return nil, &FieldError{Name: key, Reason: "must be a JSON array of strings, got null"}
	}

	seen := make(map[string]bool, len(names))
	for _, name := range names {
		switch {
		case !variableName.MatchString(name):
			return nil, &FieldError{Name: key, Reason: fmt.Sprintf("variable name %q must match %s", name, variableName)}
		case reservedVariables[name]:
			return nil, &FieldError{Name: key, Reason: fmt.Sprintf("variable name %q is reserved", name)}
		case seen[name]:
			return nil, &FieldError{Name: key, Reason: fmt.Sprintf("variable name %q is duplicated", name)}
		}
		seen[name] = true
	}
	return names, nil
}

func parseTimeout(key, raw string, def time.Duration) (time.Duration, error) {
	if strings.TrimSpace(raw) == "" {
		return def, nil
	}
	d, err := time.ParseDuration(raw)
	if err != nil {
		return 0, &FieldError{Name: key, Reason: fmt.Sprintf("must be a Go duration (e.g. 5s, 250ms): %v", err)}
	}
	if d <= 0 {
		return 0, &FieldError{Name: key, Reason: fmt.Sprintf("must be positive, got %s", raw)}
	}
	return d, nil
}
