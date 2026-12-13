# JNI to FFM migration: agent machine setup

The agent uses `git` (fetch, push) and `gh` (CI runs, logs, artifacts, reruns), both over HTTPS with one
fine-grained token that can reach only your fork. It can't open upstream PRs; you do that yourself.

1. **Fork** the library on GitHub and enable Actions on the fork (Actions tab).
2. **Create the token** at <https://github.com/settings/personal-access-tokens/new>: Repository access
   "Only select repositories" → the fork; set an expiry covering the port. Repository permissions:

   | Permission | Access | Why |
   |---|---|---|
   | Metadata | Read | required |
   | Contents | Read and write | fetch and push the feature branch |
   | Workflows | Read and write | push commits that change `.github/workflows` |
   | Actions | Read and write | runs, logs, artifacts; rerun, cancel, manual dispatch |
   | Pull requests | Read (optional) | see the PR inside the fork |

3. **Run the setup script** on the agent machine (it installs nothing; it tells you how to install `gh`
   if missing):

   ```bash
   skills/jni-to-ffm-migration/scripts/setup-github-access.sh \
     --fork you/library --dir ~/work/library \
     --name "Your Name" --email 12345+you@users.noreply.github.com
   ```

   It prompts for the token (never stored in shell history), logs `gh` in, makes git use the same token
   for HTTPS (`gh auth setup-git`), checks that the token can push to the fork, syncs the fork's default
   branch with the original repository ("Sync fork"), clones the fork with `origin` set to its HTTPS URL,
   adds the original repository (found from the fork) as a fetch-only `upstream` remote with its tags,
   sets the commit identity for that repository only, and checks out the feature branch
   `add-ffm-support`, creating it from upstream's default branch if needed (`--branch` picks another
   name).

4. **CI trigger:** if the workflows run only on `pull_request`, open one PR inside the fork (feature branch
   → the fork's default branch); every later push reruns CI.

Don't put SSH keys registered on GitHub on the agent machine (they can push anywhere you can), and don't
export `GH_TOKEN`/`GITHUB_TOKEN` in the agent's environment (`gh` would prefer it over the stored login).
`gh` stores the token in plain text in `~/.config/gh/hosts.yml`; that's acceptable only because the token
is limited to the fork.
