# Forget WireMock requests under /<case>/ so counts start from zero on every run.
POST {{wiremock}}/__admin/requests/remove
{ "urlPattern": "/{{case}}/.*" }
HTTP 200
