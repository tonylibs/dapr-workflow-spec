# How many requests WireMock received for one method + URL.
POST {{wiremock}}/__admin/requests/count
{ "method": "{{method}}", "url": "{{url}}" }
HTTP 200
[Captures]
body: body
