# docguard.sh (sourced): before a test starts its own document portal or unmounts $XDG_RUNTIME_DIR/doc. Never the user's:
# not with an XDG_RUNTIME_DIR under /run/user/ (the session's), not on a doc mount that is there before the test's portal.
# doc_guard: 0 if the test's own; otherwise a message on stderr and 1.
doc_guard() {
  local r; r=$(readlink -f "${XDG_RUNTIME_DIR:-/run/user/$(id -u)}")
  case "$r" in /run/user/*) echo "docguard: XDG_RUNTIME_DIR $r is the session's: no document portal of a test there" >&2; return 1;; esac
  if findmnt -rn "$r/doc" > /dev/null; then echo "docguard: $r/doc is mounted already (not this test's document portal)" >&2; return 1; fi
  return 0
}
