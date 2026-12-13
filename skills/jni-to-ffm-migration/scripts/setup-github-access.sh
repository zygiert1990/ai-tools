#!/usr/bin/env bash
# Configures gh and git on an agent machine for a JNI -> FFM port: one fork, HTTPS, a fork-scoped token.
set -Eeuo pipefail

usage() {
    cat <<'EOF'
Usage:
  skills/jni-to-ffm-migration/scripts/setup-github-access.sh --fork OWNER/REPO --dir PATH \
      --name "Git Name" --email EMAIL [--branch BRANCH] [--token-file FILE]

Logs gh in with a fine-grained token limited to the fork, makes git push over HTTPS with that token,
syncs the fork's default branch with the repository it was forked from, clones the fork into PATH (or
fixes origin of an existing clone), adds the original repository as a fetch-only `upstream` remote,
sets the commit identity for that repository only, checks out the feature branch, and checks the
token's access.

  --fork        your fork, e.g. zygiert1990/Brotli4j
  --dir         where the fork is (or will be) cloned
  --name/email  commit identity for this repository; a GitHub noreply address keeps your email private
  --branch      feature branch (default: add-ffm-support); checked out, or created from the
                upstream default branch if it doesn't exist yet
  --token-file  read the token from FILE instead of prompting (delete the file afterwards)

Token: github.com/settings/personal-access-tokens/new, "Only select repositories" = the fork.
Repository permissions: Metadata read, Contents read/write, Workflows read/write, Actions read/write,
optionally Pull requests read. Nothing else.
EOF
}

FORK= DIR= NAME= EMAIL= BRANCH=add-ffm-support TOKEN_FILE=
while (( $# > 0 )); do
    case $1 in
        --fork) FORK=$2; shift 2 ;;
        --dir) DIR=$2; shift 2 ;;
        --name) NAME=$2; shift 2 ;;
        --email) EMAIL=$2; shift 2 ;;
        --branch) BRANCH=$2; shift 2 ;;
        --token-file) TOKEN_FILE=$2; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
    esac
done
for var in FORK DIR NAME EMAIL; do
    if [[ -z ${!var} ]]; then
        echo "Error: --${var,,} is required." >&2
        usage >&2
        exit 2
    fi
done
[[ $FORK =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] || { echo "Error: expected OWNER/REPO: $FORK" >&2; exit 2; }

fail() { echo "FAIL  $*" >&2; exit 1; }
ok() { echo "OK    $*"; }
warn() { echo "WARN  $*"; }

# ── Tools ──
command -v git >/dev/null || fail "git is not installed (sudo apt install git)."
if ! command -v gh >/dev/null; then
    cat >&2 <<'EOF'
FAIL  gh is not installed. On Debian/Ubuntu (see https://github.com/cli/cli/blob/trunk/docs/install_linux.md):
  sudo mkdir -p -m 755 /etc/apt/keyrings
  wget -qO- https://cli.github.com/packages/githubcli-archive-keyring.gpg | sudo tee /etc/apt/keyrings/githubcli-archive-keyring.gpg >/dev/null
  sudo chmod go+r /etc/apt/keyrings/githubcli-archive-keyring.gpg
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/githubcli-archive-keyring.gpg] https://cli.github.com/packages stable main" | sudo tee /etc/apt/sources.list.d/github-cli.list >/dev/null
  sudo apt update && sudo apt install gh
EOF
    exit 1
fi
ok "git $(git --version | awk '{print $3}'), gh $(gh --version | awk 'NR==1{print $3}')"
if [[ -n ${GH_TOKEN:-}${GITHUB_TOKEN:-} ]]; then
    warn "GH_TOKEN/GITHUB_TOKEN is set in this shell; gh prefers it over the stored login. Unset it in the agent's environment."
fi

# ── gh login (token never on the command line or in shell history) ──
if [[ -n $TOKEN_FILE ]]; then
    [[ -r $TOKEN_FILE ]] || fail "cannot read $TOKEN_FILE"
    TOKEN=$(tr -d '[:space:]' < "$TOKEN_FILE")
else
    read -rsp "Fine-grained token for $FORK: " TOKEN
    echo
fi
[[ $TOKEN == github_pat_* ]] || warn "the token doesn't look fine-grained (github_pat_...); classic tokens can't be limited to one repository."
printf '%s\n' "$TOKEN" | gh auth login --hostname github.com --git-protocol https --with-token
unset TOKEN
gh auth setup-git --hostname github.com
gh config set git_protocol https --host github.com
ok "gh logged in as $(gh api user --jq .login 2>/dev/null || echo '?'); git uses gh as its HTTPS credential helper"

# ── Token access to the fork ──
push=$(gh api "repos/$FORK" --jq .permissions.push 2>/dev/null) || fail "the token can't read $FORK: check repository access."
[[ $push == true ]] || fail "the token can't push to $FORK: Contents must be read/write."
ok "token can push to $FORK"
if workflows=$(gh api "repos/$FORK/actions/workflows" --jq '.workflows[] | "\(.state)  \(.path)"' 2>/dev/null); then
    ok "Actions readable; workflows:"
    sed 's/^/        /' <<< "${workflows:-(none)}"
    if grep -q '^disabled' <<< "$workflows"; then
        warn "some workflows are disabled: enable them on the fork's Actions tab."
    fi
else
    warn "can't list workflows: Actions must be read/write, and Actions enabled on the fork (Actions tab)."
fi

# ── Sync the fork's default branch with its parent (GitHub's "Sync fork") ──
parent=$(gh api "repos/$FORK" --jq '.parent.full_name // empty')
parent_default=$(gh api "repos/$FORK" --jq '.parent.default_branch // empty')
default=$(gh api "repos/$FORK" --jq .default_branch)
if [[ -z $parent ]]; then
    warn "$FORK is not a fork on GitHub; nothing to sync."
elif gh repo sync "$FORK" --branch "$default" >/dev/null 2>&1; then
    ok "synced $FORK:$default with $parent"
else
    warn "couldn't sync $FORK:$default with $parent (diverged?); sync it on GitHub before the agent starts."
fi

# ── Clone ──
FORK_URL="https://github.com/$FORK.git"
if [[ -d $DIR/.git ]]; then
    git -C "$DIR" remote set-url origin "$FORK_URL" 2>/dev/null || git -C "$DIR" remote add origin "$FORK_URL"
    git -C "$DIR" fetch --quiet origin
    ok "existing clone $DIR: origin = $FORK_URL"
else
    git clone --quiet "$FORK_URL" "$DIR"
    ok "cloned $FORK into $DIR"
fi

# ── upstream: the repository the fork came from, fetch-only ──
base="origin/$default"
if [[ -n $parent ]]; then
    UPSTREAM_URL="https://github.com/$parent.git"
    git -C "$DIR" remote set-url upstream "$UPSTREAM_URL" 2>/dev/null || git -C "$DIR" remote add upstream "$UPSTREAM_URL"
    # A push to upstream fails locally instead of reaching GitHub.
    git -C "$DIR" remote set-url --push upstream DISABLED
    git -C "$DIR" fetch --quiet --tags upstream
    base="upstream/$parent_default"
    ok "upstream = $UPSTREAM_URL (fetch only, tags fetched)"
fi

git -C "$DIR" config user.name "$NAME"
git -C "$DIR" config user.email "$EMAIL"
ok "commit identity for $DIR: $NAME <$EMAIL>"

# ── Feature branch ──
[[ $BRANCH != "$default" ]] || fail "the feature branch must not be the fork's default branch ($default)."
if git -C "$DIR" show-ref --verify --quiet "refs/heads/$BRANCH"; then
    git -C "$DIR" switch --quiet "$BRANCH"
    ok "checked out local $BRANCH"
elif git -C "$DIR" show-ref --verify --quiet "refs/remotes/origin/$BRANCH"; then
    git -C "$DIR" switch --quiet --track "origin/$BRANCH"
    ok "checked out $BRANCH (tracks origin/$BRANCH)"
else
    git -C "$DIR" switch --quiet -c "$BRANCH" --no-track "$base"
    ok "created $BRANCH from $base (not pushed yet)"
fi

# ── SSH keys would bypass the fork-only scope ──
if ls "$HOME"/.ssh/id_* >/dev/null 2>&1; then
    warn "SSH keys found in ~/.ssh: if one is registered on GitHub, it can push to every repository you can. Remove it from this machine."
fi

cat <<EOF

Done. Remaining manual steps:
  - enable Actions on the fork (Actions tab) if it isn't already;
  - if the workflows run only on pull_request: open a PR inside the fork once (feature branch -> $default);
  - check push access with the first real push, e.g. git -C "$DIR" push -u origin $BRANCH.
EOF
