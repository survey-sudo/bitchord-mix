# Shared Obsidian knowledge base

## Current setup

The official Obsidian connector package has been installed for Codex, Claude Code,
OpenCode, and Hermes under this machine's `boxes` user. Obsidian Headless
`0.0.14` is installed in an isolated local npm prefix and exposed as
`/home/boxes/.local/bin/ob`.

The vault is not authenticated, selected, or synchronized yet. A connector teaches
an agent how to operate on vault files; it does not grant account access or
automatically load project knowledge into every conversation.

Managed Codex and Claude commands reported Template-box scope. These receipts do
not establish installation in every existing devbox, another computer, or a web
app. Verify the installation in each actual agent execution environment.

## Sign in privately on this devbox

### No paid Sync required for local knowledge

The repository knowledge entrypoint is `docs/knowledge/START_HERE.md`. Every local
harness can read the same files without an Obsidian login or subscription. This
bookkeeping remains useful before any cross-device service is connected.

For a self-hosted cross-device alternative, the community Self-hosted LiveSync
plugin supports CouchDB or object storage. Official Obsidian Headless (`ob`) does
not synchronize with that backend. A headless agent host needs a compatible
filesystem synchronization component or an Obsidian client; hosting CouchDB alone
does not expose a plain Markdown vault directory to agents.

Self-hosting and account connection are not deployed by this documentation cleanup.
Use one sync solution for each vault replica, with backups and a two-way test
before migrating valuable notes. Project reference:
https://github.com/vrtmrz/obsidian-livesync

### Optional official Obsidian Sync route

For Obsidian Sync, use an account with an active Obsidian Sync subscription.
Obsidian Headless works without an Obsidian desktop app on this machine.

Run these commands yourself in this devbox's terminal:

```sh
/home/boxes/.local/bin/ob login
/home/boxes/.local/bin/ob sync-list-remote
```

The first command prompts for account credentials and, when configured, two-factor
authentication. Enter those in the terminal, not in agent chat. Do not pass a
password on the command line. An end-to-end encrypted vault has a separate vault
encryption password, which `sync-setup` can also prompt for privately.

Tell the agent the chosen remote vault name or ID and whether the account is ready.
Those are sufficient to plan the vault binding; passwords and tokens are not needed
in the conversation.

## Bind the chosen vault

The proposed local location is `/home/boxes/vaults/BitChord-Mix`. It is a proposed
location, not an existing or connected vault. The remote vault may have any name.

After the target is known, make an initial backup of an existing vault and connect
that specific remote vault to the local directory. Replace `YOUR REMOTE VAULT`
with the actual remote name or ID:

```sh
mkdir -p /home/boxes/vaults/BitChord-Mix
/home/boxes/.local/bin/ob sync-setup --vault 'YOUR REMOTE VAULT' --path /home/boxes/vaults/BitChord-Mix --device-name bitchord-devbox
/home/boxes/.local/bin/ob sync --path /home/boxes/vaults/BitChord-Mix
/home/boxes/.local/bin/ob sync-status --path /home/boxes/vaults/BitChord-Mix
```

For an encrypted vault, run `sync-setup` yourself so its password stays private.
Initial sync reads and writes vault files; bind the intended vault before adding
project notes. Run one sync method for this vault on this machine: Headless or the
desktop app's Sync, rather than both.

Continuous synchronization is a separate operational step. It has not been
started. Use one coordinator per local vault replica; agent workers should not each
launch their own sync process or race to rewrite the same canonical note.

## How multiple harnesses share knowledge

- On this machine, agents running as the same user can work with the same local
  vault directory. They do not each need a separate Obsidian account login.
- On a different computer or hosted agent, install the connector there and provide
  access to a local vault replica. Headless Sync requires a login in that
  environment too. Installing a plugin on this devbox does not connect web-only
  conversations or other machines automatically.
- Ordinary Markdown, Bases, and Canvas operations work with local files. Obsidian
  desktop CLI commands require the desktop app to be running with its CLI enabled.
- Local filesystem access can be used without Obsidian Sync. In that case a user
  supplies the vault directory or another synchronization mechanism; an Obsidian
  account alone does not expose an unsynced local vault to this devbox.

## Knowledge entrypoint after the vault is connected

Keep the project entrypoint short and make each harness read it at task startup.
The connector alone does not enforce this. Once the real vault path and entry note
are confirmed, add that exact path to the repository's agent instructions and to
any harness that does not consume those instructions.

Recommended content:

- A start note linking current scope, protected musical behaviours, and latest
  evidence. This must distinguish shipped code from proposed vc104/V4 work.
- Verified findings with source commit, file or artifact, scope, and verification
  date. Record unknowns explicitly.
- Decisions and their reasons, including which older decisions were superseded.
- Original AI Studio documents retained verbatim as historical source material.
  Their assertions must not automatically become verified facts.
- Experiments and listening results, recording actual execution variant, stems,
  cues, and failure reasons instead of only recipe names or suite averages.

For this project, earlier NPU/GPU claims and the vc103 no-stem render coverage
already need evidence-aware treatment. A shared vault should preserve the
corrections instead of repeatedly reintroducing the earlier unsupported claims.

## Other clients

The official connector directory links installations for ChatGPT, Claude, Cursor,
Antigravity, and other agents. Each client still needs an appropriate way to access
the vault. Restart or refresh sessions where newly installed skills are not yet
visible. Session-level tool restrictions can still prevent an installed skill from
being used.

## Official references

- Connectors: https://obsidian.md/help/connectors
- Connector repository: https://github.com/obsidianmd/obsidian-skills
- Headless client and authentication: https://github.com/obsidianmd/obsidian-headless
- Headless Sync: https://obsidian.md/help/sync/headless
