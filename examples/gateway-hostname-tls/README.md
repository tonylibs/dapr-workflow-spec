# Gateway on a hostname with HTTPS

Runs dws-console, the Admin API and Dex on a local cluster behind the chart's bundled APISIX
Gateway at **https://dws.local:8443**:

| Path | Backend |
|---|---|
| `/` | `dws-console` |
| `/dws-admin/*` | `dws-admin`, via its Dapr sidecar (bearer token checked there) |
| `/dex/*` | in-chart Dex |

Use this instead of [`use-existing-infra`](../use-existing-infra) when you want a real hostname.
A hostname needs HTTPS: the console signs in with PKCE, and browsers only provide
`crypto.subtle` in a secure context (HTTPS or `localhost`). On plain `http://dws.local` the
Sign in button fails with "Crypto.subtle is available only in secure contexts (HTTPS)".

## Requirements

- A chart that:
  - serves Dex at `<hostname>/dex` through the Gateway and derives the sidecars' token check from
    it (roadmap 12.3c);
  - defaults `apisix.ingress-controller.config.listenerPortMatchMode` to `"off"`. With `auto`,
    every route returns 404 once the Gateway has both HTTP and HTTPS listeners.
- A console with full-page session restoration. Dex ignores `prompt=none`, so the older
  iframe-based restore times out and the console shows "Authentication unavailable".
- Dapr already installed in the cluster (`dapr.enabled: false` in [`values.yaml`](values.yaml)).
  Remove that line to let the chart install Dapr.
- [mkcert](https://github.com/FiloSottile/mkcert), for a certificate your browser trusts.

## Steps

Run these from the repository root. They assume release `dws` in namespace `dws-system`, and
local port 8443 for HTTPS.

1. Create a local CA your browser trusts, and a certificate for `dws.local`:

   ```powershell
   mkcert -install
   ```

   ```powershell
   mkcert -cert-file dws.local.pem -key-file dws.local-key.pem dws.local
   ```

2. Store the certificate as the TLS Secret the Gateway's HTTPS listener uses:

   ```powershell
   kubectl create namespace dws-system
   ```

   ```powershell
   kubectl create secret tls dws-local-tls -n dws-system --cert dws.local.pem --key dws.local-key.pem
   ```

3. Point `dws.local` at your machine. As Administrator, add this line to
   `C:\Windows\System32\drivers\etc\hosts` (`/etc/hosts` on macOS/Linux):

   ```
   127.0.0.1 dws.local
   ```

4. Build the console with the issuer the browser uses. The published image bakes
   `http://dex.dws.local/dex` at build time:

   ```powershell
   docker build -t dws-console:local --build-arg VITE_OIDC_ISSUER_URI=https://dws.local:8443/dex dws-console
   ```

   On a kind-based cluster (including Docker Desktop's multi-node one), also load the image
   into the nodes, for example `kind load docker-image dws-console:local`.

5. Install:

   ```powershell
   helm install dws charts/dws -n dws-system -f examples/gateway-hostname-tls/values.yaml
   ```

6. Forward HTTPS from the Gateway:

   ```powershell
   kubectl port-forward -n dws-system svc/dws-apisix-gateway 8443:443
   ```

7. Open https://dws.local:8443/, click **Sign in**, and log in as `admin@dws.local`. The
   password is in the `dws-dex-admin-credentials` Secret:

   ```powershell
   kubectl -n dws-system get secret dws-dex-admin-credentials -o jsonpath="{.data.password}" | %{ [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($_)) }
   ```

## Troubleshooting

- **`{"error_msg":"404 Route Not Found"}` on every path.**
  - **Right after install:** the ingress controller syncs routes once APISIX is up, which can
    take a minute. Retry before digging further.
  - **If it persists:** check that `apisix.ingress-controller.config.listenerPortMatchMode` is
    `"off"`, quoted. The chart defaults to it; an older chart, or an override back to `auto`,
    breaks routing. With the HTTP and HTTPS listeners on two ports, `auto` adds
    `server_port in [80, 443]` to every route. APISIX compares that with the port it listens on
    (9080/9443), so nothing matches. After changing it, restart `deploy/dws-ingress-controller`.
- **`curl` on Windows fails with exit code 60 against a mkcert or self-made CA.** Schannel
  tries to check certificate revocation, and a local CA has no CRL. Add `--ssl-no-revoke`.

## Using port 443 instead

If you can forward or expose the Gateway on 443 (`kubectl port-forward ... 443:443`, a
LoadBalancer, or a NodePort mapped to 443), the URL is https://dws.local with no port.

- Delete `dex.issuer` and `dex.consoleRedirectURI` from [`values.yaml`](values.yaml). The chart
  then derives `https://dws.local/dex` and `https://dws.local/` from the hostname.
- Build the console with `VITE_OIDC_ISSUER_URI=https://dws.local/dex`.

## Changing the hostname

Use the same name in four places:

- `apiGateway.hostname`;
- the certificate (`mkcert <name>`);
- the hosts entry;
- the URLs in `dex.issuer`, `dex.consoleRedirectURI` and the console's `VITE_OIDC_ISSUER_URI`.

The issuer must match on every side, or tokens are rejected.
