# OpenVEX documents

One [OpenVEX](https://openvex.dev/) document per release, named
`percona-search-mongodb-<version>-<release>.vex.json` (for example
`percona-search-mongodb-1.79.1-4.vex.json`).

On every push to `main` the documents are published to the CVE status GitHub
Page (`.github/workflows/deploy-site.yml`) and applied by the daily scan
(`.github/cve-status/scan-releases.sh`): vulnerabilities a document marks
`fixed` or `not_affected` are not reported for that release. Products are
Package URLs of the SBOM components, for example
`pkg:maven/org.apache.lucene/lucene-core@10.1.0`.
