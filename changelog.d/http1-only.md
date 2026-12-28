### Added
- **Use only HTTP/1.1 for a provider.** Some proxies and gateways break long requests over HTTP/2. A provider's Network settings have a new switch, off by default, that keeps its connections to HTTP/1.1. Not yet tried on a phone or against such a gateway. (#778)
