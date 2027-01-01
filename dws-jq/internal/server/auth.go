package server

import (
	"crypto/sha256"
	"crypto/subtle"
	"net/http"
)

// appTokenHeader is the header daprd sets on every call it makes into its app
// when the app has an API token. daprd overwrites a value the caller sent, so
// only a request from the sidecar can carry the right one.
const appTokenHeader = "dapr-api-token"

// appToken checks that a request came through the app's own sidecar. It keeps
// only the token's digest, so the token itself cannot end up in a log.
type appToken struct {
	required bool
	digest   [sha256.Size]byte
}

// newAppToken returns a check for token, or one that admits everything when
// token is empty.
func newAppToken(token string) appToken {
	return appToken{required: token != "", digest: sha256.Sum256([]byte(token))}
}

// admits reports whether r may call the app. Comparing digests takes the same
// time for a missing, short or wrong token.
func (t appToken) admits(r *http.Request) bool {
	if !t.required {
		return true
	}
	supplied := sha256.Sum256([]byte(r.Header.Get(appTokenHeader)))
	return subtle.ConstantTimeCompare(supplied[:], t.digest[:]) == 1
}
