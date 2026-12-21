# The UmbraDB server

The modules of an UmbraDB server the app reads, and what it shows when one is missing. UmbraDB's
[reaching-a-server.md](https://github.com/midnightntwrk/umbradb/blob/main/docs/private-sync/reaching-a-server.md)
says how to run a server.

| Module | Its routes | Needed for |
|---|---|---|
| `mod-shielded` | `/shielded/…`, the topic `shielded.generations` | Shielded tokens |
| `mod-dust` | `/dust/…`, the topic `dust.generations` | Dust, and so the fee of any transfer |
| `mod-unshielded` | `/unshielded/…`, the topic `unshielded.changes` | Unshielded tokens; optional |
| `core-ledger-parameters` | `/chain/parameters` | The ledger parameters |

**The server's revision**: the app asks UmbraDB's routes and topics by area, as UmbraDB serves them from `07fe2633`
on: `/shielded/…`, `/dust/…`, `/unshielded/…`, `/chain/parameters`, and the topics `shielded.generations`,
`dust.generations` and `unshielded.changes`. A server that does not serve one of the three modules answers its routes
`404`: the app shows that part as not served and syncs the others. An earlier server, which named the routes by module
(`/mod-shielded/…`, `mod-shielded.generations`), answers every one of them `404`, so each part shows as not served and
nothing is synced from it.
