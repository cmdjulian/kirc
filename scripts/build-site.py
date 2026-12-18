#!/usr/bin/env python3
"""Stage the Zensical site sources from the documentation that lives in the repository.

The docs site (https://cmdjulian.github.io/kirc/) is built from two kinds of source, both edited in place:

- the READMEs (`README.md`, `kirc-cli/README.md`), which are split by their `##` / `###` sections into focused
  pages, plus `CHANGELOG.md`, `docs/migration-v1-to-v2.md`, `integration/README.md` and `benchmarks/README.md`;
- the hand-written library guide in `docs/library/*.md` (except its `README.md`), staged one page per file.

The README's library sections are short summaries that link to the library guide; when you change a library topic,
update both. Every README / CLI README section must be mapped below: an unknown section fails the build, and so does
a nav entry in `zensical.toml` without a staged page (or a staged page missing from the nav).

While staging, the script:
- drops `<!-- site:skip -->` ... `<!-- /site:skip -->` regions (badges and self-links meant for GitHub only),
- promotes headings so every page has exactly one H1,
- rewrites relative links: links to another staged page (or to a heading that moved to another page) become relative
  `.md` links with the anchor Zensical generates, links to images or assets under `docs/` point to the copies in
  `build/zensical-src/`, links to the site itself become relative page links, and every other repository-relative
  link becomes an absolute `github.com/blob/main` URL. An anchor that does not resolve fails the build.

Usage (only the standard library is needed; the nav check needs Python 3.11+ for `tomllib`):

    python3 scripts/build-site.py            # stage once, then `zensical build` or `zensical serve`
    python3 scripts/build-site.py --watch    # re-stage whenever a source changes (run `zensical serve` alongside)

`zensical serve` watches only the staged copies in `build/zensical-src`, so re-run this script (or keep `--watch`
running) after editing a source. `.github/workflows/docs.yml` runs both steps in CI.
"""

from __future__ import annotations

import os
import posixpath
import re
import shutil
import sys
import time
import unicodedata

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
STAGING_DIR = os.path.join(REPO_ROOT, "build", "zensical-src")
CONFIG_FILE = os.path.join(REPO_ROOT, "zensical.toml")
GITHUB_BLOB_BASE = "https://github.com/cmdjulian/kirc/blob/main/"
SITE_URL = "https://cmdjulian.github.io/kirc/"

LIBRARY_DIR = "docs/library"
# docs/library/README.md tells GitHub readers to use the site; it is not a site page.
LIBRARY_EXCLUDES = {"README.md"}

# Whole-file sources and the page each one is staged as.
STANDALONE_PAGES = {
    "CHANGELOG.md": "changelog.md",
    "docs/migration-v1-to-v2.md": "migration-v1-to-v2.md",
    "integration/README.md": "dev/integration.md",
    "benchmarks/README.md": "dev/benchmarks.md",
}


def library_sources() -> list[str]:
    """The library guide pages: every `docs/library/*.md` except the excluded ones (the single list, see L7)."""
    names = sorted(os.listdir(os.path.join(REPO_ROOT, LIBRARY_DIR)))
    return [f"{LIBRARY_DIR}/{n}" for n in names if n.endswith(".md") and n not in LIBRARY_EXCLUDES]


# Canonical landing page for each repo-relative source file (links to the file without an anchor go here).
SOURCE_PAGE_MAP = {
    "README.md": "index.md",
    "kirc-cli/README.md": "cli/index.md",
    **STANDALONE_PAGES,
    **{src: "library/" + posixpath.basename(src) for src in library_sources()},
}

# GitHub anchors of README sections that are not staged themselves but have a site equivalent.
# (source, github_fragment) -> (source, github_fragment) of the heading to link instead, or (page, None) for a page top.
ANCHOR_ALIASES: dict[tuple[str, str], tuple[str, str | None]] = {
    ("README.md", "library-guide"): ("library/modules.md", None),
}

# Directories copied into the staging dir; docs/images/x.gif -> images/x.gif.
MEDIA_DIRS = ("docs/images", "docs/assets")

# `[text](target)`, `[text](<target>)` and `[text](target "title")`.
MARKDOWN_LINK = re.compile(r'(\]\()(<[^>\n]+>|[^)\s]+)((?:\s+"[^"\n]*")?\))')
# Reference-style definitions: `[label]: target`.
LINK_DEFINITION = re.compile(r"^( {0,3}\[[^\]\n]+\]:[ \t]+)(<[^>\n]+>|\S+)", re.MULTILINE)
HTML_URL_ATTR = re.compile(r'((?:src|href)=")([^"\s]+)(")')
HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)(?:\s+#+)?\s*$")
FENCE_RE = re.compile(r"^\s*(```|~~~)")
SKIP_REGION = re.compile(r"^<!-- site:skip -->\n.*?^<!-- /site:skip -->\n", re.MULTILINE | re.DOTALL)
# Invisible marker placed after each source heading, carrying its GitHub anchor through splitting and promotion.
ANCHOR_MARKER = re.compile(r"^<!-- gh-anchor: (\S+) -->\n", re.MULTILINE)


class BuildError(Exception):
    pass


# --- slugs ---------------------------------------------------------------------------------------------------------


def _heading_text(heading: str) -> str:
    """Plain text of a heading: code spans unwrapped, links reduced to their text, inline HTML removed."""
    text = re.sub(r"`([^`]*)`", r"\1", heading)
    text = re.sub(r"!?\[([^\]]*)\]\([^)]*\)", r"\1", text)
    return re.sub(r"<[^>]+>", "", text)


def github_slug(heading: str) -> str:
    """GitHub's heading anchor: lowercase, punctuation dropped, every space becomes `-` (so `a & b` -> `a--b`)."""
    text = _heading_text(heading).strip().lower()
    text = re.sub(r"[^\w\- ]", "", text)
    return text.replace(" ", "-")


def site_slug(heading: str) -> str:
    """Python-Markdown's `toc` slug, which Zensical uses: ASCII-folded, runs of `-`/spaces collapse to one `-`."""
    text = unicodedata.normalize("NFKD", _heading_text(heading)).encode("ascii", "ignore").decode("ascii")
    text = re.sub(r"[^\w\s-]", "", text).strip().lower()
    return re.sub(r"[-\s]+", "-", text)


def _unique(slug: str, seen: dict[str, int], separator: str) -> str:
    if slug not in seen:
        seen[slug] = 0
        return slug
    seen[slug] += 1
    return f"{slug}{separator}{seen[slug]}"


# --- markdown helpers ----------------------------------------------------------------------------------------------


def iter_lines_outside_fences(text: str):
    """Yield `(line, in_fence)` for every line (with its line ending)."""
    in_fence = False
    for line in text.splitlines(keepends=True):
        if FENCE_RE.match(line):
            in_fence = not in_fence
            yield line, True
        else:
            yield line, in_fence


def strip_skip_regions(text: str) -> str:
    """Drop `<!-- site:skip -->` ... `<!-- /site:skip -->` regions (GitHub-only content)."""
    text = SKIP_REGION.sub("", text)
    if "site:skip" in text:
        raise BuildError("unbalanced <!-- site:skip --> / <!-- /site:skip --> markers")
    return text


def mark_anchors(text: str) -> str:
    """Put an anchor marker after every heading, holding the slug GitHub gives it in the source file."""
    out: list[str] = []
    seen: dict[str, int] = {}
    for line, in_fence in iter_lines_outside_fences(text):
        out.append(line)
        m = None if in_fence else HEADING_RE.match(line)
        if m:
            if not line.endswith("\n"):
                out[-1] = line + "\n"
            out.append(f"<!-- gh-anchor: {_unique(github_slug(m.group(2)), seen, '-')} -->\n")
    return "".join(out)


def split_sections(text: str, level: int) -> tuple[str, list[tuple[str, str]]]:
    """Split markdown into (preamble, [(title, section_markdown), ...]) at headings of exactly `level`."""
    prefix = "#" * level + " "
    preamble = ""
    sections: list[tuple[str, list[str]]] = []
    current: list[str] = []
    for line, in_fence in iter_lines_outside_fences(text):
        if not in_fence and line.startswith(prefix):
            if sections:
                sections[-1] = (sections[-1][0], current)
            else:
                preamble = "".join(current)
            sections.append((line[len(prefix) :].strip(), []))
            current = [line]
        else:
            current.append(line)
    if sections:
        sections[-1] = (sections[-1][0], current)
    else:
        preamble = "".join(current)
    return preamble, [(title, "".join(lines)) for title, lines in sections]


def promote_headings(text: str, levels: int) -> str:
    """Shift markdown headings up by `levels` (e.g. `##` -> `#`), ignoring fenced code blocks."""
    out: list[str] = []
    for line, in_fence in iter_lines_outside_fences(text):
        m = None if in_fence else HEADING_RE.match(line)
        if m:
            line = f"{'#' * max(1, len(m.group(1)) - levels)} {m.group(2)}\n"
        out.append(line)
    return "".join(out)


def strip_trailing_hr(text: str) -> str:
    """Remove a trailing horizontal rule (`---`) left behind after splitting sections."""
    return re.sub(r"\n+---\s*$", "\n", text.rstrip() + "\n")


def section(text: str, levels: int = 0) -> str:
    return promote_headings(strip_trailing_hr(text), levels)


def enable_details_markdown(text: str) -> str:
    """Add `markdown="1"` to `<details>` tags so `md_in_html` renders Markdown inside them."""
    return re.sub(r"<details(?![^>]*\bmarkdown=)(?=[\s>])", '<details markdown="1"', text)


def heading_levels(text: str) -> list[int]:
    return [
        len(m.group(1))
        for line, in_fence in iter_lines_outside_fences(text)
        if not in_fence and (m := HEADING_RE.match(line))
    ]


# --- pages ---------------------------------------------------------------------------------------------------------


def read_repo_file(rel_path: str) -> str:
    with open(os.path.join(REPO_ROOT, rel_path), encoding="utf-8") as f:
        return mark_anchors(strip_skip_regions(f.read()))


def where_to_next(items: list[str]) -> str:
    return "## Where to next\n\n" + "".join(f"- {item}\n" for item in items)


Part = tuple[str, str]  # (source_rel, markdown)


def build_pages() -> list[tuple[str, list[Part]]]:
    """Return `[(staged_rel, [(source_rel, markdown), ...]), ...]` for every page of the site."""
    pages: list[tuple[str, list[Part]]] = []

    # 1. README.md
    readme_preamble, readme_sections = split_sections(read_repo_file("README.md"), 2)
    index_parts: list[Part] = [("README.md", section(readme_preamble))]
    building_parts: list[Part] = []  # the library build, then the CLI build, then the documentation site
    building_tail: list[Part] = []
    for title, body in readme_sections:
        if title == "Everything supported at a glance":
            index_parts.append(("README.md", section(body)))
        elif title == "The `kirc` CLI":
            # The intro (cheat sheet and demos) repeats cli/index.md and cli/tour.md, so only the subsections are used.
            _, cli_subs = split_sections(body, 3)
            agent_parts: list[Part] = [
                (
                    "",
                    "# AI agents & MCP\n\nkirc works the same for LLM agents and CI pipelines as for people: structured"
                    " output, previews of every change, an installable agent skill and an MCP server.\n",
                )
            ]
            for sub_title, sub_body in cli_subs:
                if sub_title == "Why kirc?":
                    pages.append(("cli/why-kirc.md", [("README.md", section(sub_body, 2))]))
                elif sub_title in ("Built for AI agents & CI automation", "Use with AI agents (MCP)"):
                    agent_parts.append(("README.md", section(sub_body, 1)))
                elif sub_title == "Install":
                    pass  # superseded by cli/install.md, staged from kirc-cli/README.md
                else:
                    raise BuildError(f"unmapped section '### {sub_title}' under '## {title}' in README.md")
            pages.append(("cli/agents.md", agent_parts))
        elif title == "Getting started with the modules":
            pass  # superseded by library/modules.md
        elif title == "Quick start":
            pages.append(("library/quick-start.md", [("README.md", section(body, 1))]))
        elif title == "Library guide":
            pass  # a table of the library pages, which the site nav already lists (anchor aliased to modules.md)
        elif title == "Building from source":
            # The CLI build (from kirc-cli/README.md) goes between the library build and the documentation site.
            build_intro, build_subs = split_sections(body, 3)
            building_parts.append(("README.md", section(build_intro, 1)))
            for sub_title, sub_body in build_subs:
                if sub_title == "Documentation site":
                    building_tail.append(("README.md", section(sub_body, 1)))
                else:
                    raise BuildError(f"unmapped section '### {sub_title}' under '## {title}' in README.md")
        elif title == "License":
            pass  # shown in the site footer (`copyright` in zensical.toml)
        else:
            raise BuildError(f"unmapped section '## {title}' in README.md: map it in scripts/build-site.py")
    index_parts.append(
        (
            "",
            where_to_next(
                [
                    "**Use the CLI:** [Install](cli/install.md), then take the [Quick tour](cli/tour.md).",
                    "**Use the library:** [Modules & dependencies](library/modules.md), then the"
                    " [Quick start](library/quick-start.md).",
                    "**Upgrading from 1.x:** [Migrating from kirc 1.x to 2.0](migration-v1-to-v2.md).",
                ]
            ),
        )
    )
    pages.insert(0, ("index.md", index_parts))

    # 2. kirc-cli/README.md
    cli_preamble, cli_sections = split_sections(read_repo_file("kirc-cli/README.md"), 2)
    pages.append(
        (
            "cli/index.md",
            [
                ("kirc-cli/README.md", section(cli_preamble)),
                (
                    "",
                    where_to_next(
                        [
                            "[Install](install.md) the binary or container image.",
                            "Take the [Quick tour](tour.md), then look up details in [Commands](commands.md).",
                            "Move images between registries, archives and the Docker daemon with"
                            " [Transports & piping](transports.md).",
                            "Set credentials, the cache and defaults in [Configuration & behavior](configuration.md).",
                            "See how kirc compares to the tools you may already use in [Why kirc?](why-kirc.md).",
                            "Drive kirc from LLM agents and CI pipelines with [AI agents & MCP](agents.md).",
                        ]
                    ),
                ),
            ],
        )
    )
    cli_section_map = {
        "Install": "cli/install.md",
        "Quick tour": "cli/tour.md",
        "Commands": "cli/commands.md",
        "Transports & piping": "cli/transports.md",
        "Configuration & behavior": "cli/configuration.md",
    }
    for title, body in cli_sections:
        if title in cli_section_map:
            pages.append((cli_section_map[title], [("kirc-cli/README.md", section(body, 1))]))
        elif title == "Build from source":
            # Placed on dev/building.md after the README's library build, so it stays a level-2 heading.
            cli_build = body.replace("## Build from source", "## Building the `kirc` CLI", 1)
            building_parts.append(("kirc-cli/README.md", section(cli_build)))
        else:
            raise BuildError(f"unmapped section '## {title}' in kirc-cli/README.md: map it in scripts/build-site.py")
    pages.append(("dev/building.md", building_parts + building_tail))

    # 3. Library guide (docs/library/*.md)
    for src in library_sources():
        pages.append((SOURCE_PAGE_MAP[src], [(src, read_repo_file(src))]))

    # 4. Whole-file pages
    for src, staged in STANDALONE_PAGES.items():
        pages.append((staged, [(src, read_repo_file(src))]))

    return pages


# --- anchors and links ---------------------------------------------------------------------------------------------

AnchorMap = dict[str, dict[str, tuple[str, "str | None"]]]  # source -> github fragment -> (page, site fragment)


def resolve_anchors(pages: list[tuple[str, list[Part]]]) -> tuple[AnchorMap, list[tuple[str, list[Part]]]]:
    """Map every source heading's GitHub anchor to (page, site anchor) and remove the markers from the parts."""
    anchors: AnchorMap = {}
    cleaned: list[tuple[str, list[Part]]] = []
    for staged, parts in pages:
        seen: dict[str, int] = {}
        new_parts: list[Part] = []
        for source, text in parts:
            last_site_slug = None
            for line, in_fence in iter_lines_outside_fences(text):
                if in_fence:
                    continue
                m = HEADING_RE.match(line)
                if m:
                    last_site_slug = _unique(site_slug(m.group(2)), seen, "_")
                    if len(m.group(1)) == 1:
                        last_site_slug = None  # the page title: link to the page itself
                    continue
                marker = ANCHOR_MARKER.match(line)
                if marker and source:
                    anchors.setdefault(source, {}).setdefault(marker.group(1), (staged, last_site_slug))
            new_parts.append((source, ANCHOR_MARKER.sub("", text)))
        cleaned.append((staged, new_parts))
    return anchors, cleaned


def relative_staged_link(target_staged: str, current_staged: str) -> str:
    """POSIX relative link from `current_staged` to `target_staged` within STAGING_DIR."""
    return posixpath.relpath(target_staged, start=posixpath.dirname(current_staged) or ".")


def page_link(dest: str, fragment: str | None, current: str) -> str:
    if dest == current:
        return "#" + fragment if fragment else "#"
    return relative_staged_link(dest, current) + ("#" + fragment if fragment else "")


def resolve_fragment(source: str, fragment: str, anchors: AnchorMap) -> tuple[str, str | None]:
    """(page, site fragment) for `source#fragment`, following ANCHOR_ALIASES; fails if the anchor does not exist."""
    alias = ANCHOR_ALIASES.get((source, fragment))
    if alias:
        target, target_fragment = alias
        if target_fragment is None:
            return target, None
        return resolve_fragment(target, target_fragment, anchors)
    hit = anchors.get(source, {}).get(fragment)
    if not hit:
        raise BuildError(f"link to '{source}#{fragment}': no such heading on the site (fix the link or ANCHOR_ALIASES)")
    return hit


def rewrite_target(target: str, source: str, staged: str, anchors: AnchorMap) -> str:
    """Rewrite one link target written in `source` for the staged page `staged`."""
    if target.startswith(SITE_URL):
        path, _, fragment = target[len(SITE_URL) :].partition("#")
        path = path.strip("/")
        candidates = [path + ".md", path + "/index.md"] if path else ["index.md"]
        dest = next((c for c in candidates if c in STAGED_PAGES), None)
        if dest is None:
            raise BuildError(f"link '{target}' in {source} points to a site page that is not staged")
        return page_link(dest, fragment or None, staged)
    if re.match(r"^[a-z][a-z0-9+.-]*:", target):  # https:, mailto:, ...
        return target
    if not source:  # text generated here, already in site terms
        return target

    path, _, fragment = target.partition("#")
    if not path:
        if not fragment:
            return target
        dest, site_fragment = resolve_fragment(source, fragment, anchors)
        return page_link(dest, site_fragment, staged)

    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(source), path))
    if any(resolved.startswith(media + "/") for media in MEDIA_DIRS):
        return relative_staged_link(resolved[len("docs/") :], staged) + ("#" + fragment if fragment else "")
    if resolved in SOURCE_PAGE_MAP:
        if fragment:
            dest, site_fragment = resolve_fragment(resolved, fragment, anchors)
            return page_link(dest, site_fragment, staged)
        return page_link(SOURCE_PAGE_MAP[resolved], None, staged)
    if not os.path.exists(os.path.join(REPO_ROOT, resolved)):
        raise BuildError(f"link '{target}' in {source} points to '{resolved}', which does not exist")
    return GITHUB_BLOB_BASE + resolved + ("#" + fragment if fragment else "")


# Every staged page path, set by stage() before links are rewritten.
STAGED_PAGES: set[str] = set()


def rewrite_part(text: str, source: str, staged: str, anchors: AnchorMap) -> str:
    def sub(m: re.Match) -> str:
        target = m.group(2)
        bracketed = target.startswith("<") and target.endswith(">")
        new = rewrite_target(target[1:-1] if bracketed else target, source, staged, anchors)
        return m.group(1) + (f"<{new}>" if bracketed else new) + (m.group(3) if m.lastindex >= 3 else "")

    out: list[str] = []
    # Only rewrite outside fenced code blocks, so code samples stay untouched.
    chunk: list[str] = []
    for line, in_fence in iter_lines_outside_fences(text):
        if in_fence:
            if chunk:
                out.append(_rewrite_chunk("".join(chunk), sub))
                chunk = []
            out.append(line)
        else:
            chunk.append(line)
    if chunk:
        out.append(_rewrite_chunk("".join(chunk), sub))
    return "".join(out)


def _rewrite_chunk(text: str, sub) -> str:
    text = enable_details_markdown(text)
    text = MARKDOWN_LINK.sub(sub, text)
    text = LINK_DEFINITION.sub(sub, text)
    return HTML_URL_ATTR.sub(sub, text)


# --- checks --------------------------------------------------------------------------------------------------------


def nav_pages(nav) -> list[str]:
    """Every page path in the `nav` of zensical.toml (strings and `{ "Label" = ... }` entries, nested)."""
    found: list[str] = []
    if isinstance(nav, str):
        found.append(nav)
    elif isinstance(nav, list):
        for item in nav:
            found.extend(nav_pages(item))
    elif isinstance(nav, dict):
        for value in nav.values():
            found.extend(nav_pages(value))
    return found


def check_nav(staged: list[str]) -> None:
    try:
        import tomllib
    except ModuleNotFoundError:  # Python < 3.11: CI (3.13) still runs the check
        print("note: Python < 3.11, skipping the nav check (needs tomllib)", file=sys.stderr)
        return
    with open(CONFIG_FILE, "rb") as f:
        nav = nav_pages(tomllib.load(f)["project"]["nav"])
    duplicates = sorted({p for p in nav if nav.count(p) > 1})
    missing = sorted(set(nav) - set(staged))
    orphans = sorted(set(staged) - set(nav))
    problems = []
    if duplicates:
        problems.append(f"listed twice in the nav: {duplicates}")
    if missing:
        problems.append(f"in the nav of zensical.toml but not staged: {missing}")
    if orphans:
        problems.append(f"staged but missing from the nav of zensical.toml: {orphans}")
    if problems:
        raise BuildError("; ".join(problems))


def check_headings(staged: str, text: str) -> None:
    levels = heading_levels(text)
    if levels.count(1) != 1 or not levels or levels[0] != 1:
        raise BuildError(f"{staged}: needs exactly one H1, as its first heading (levels: {levels})")
    for previous, current in zip(levels, levels[1:]):
        if current > previous + 1:
            raise BuildError(f"{staged}: heading level jumps from H{previous} to H{current}")


# --- main ----------------------------------------------------------------------------------------------------------


def stage() -> int:
    global STAGED_PAGES
    anchors, pages = resolve_anchors(build_pages())
    STAGED_PAGES = {staged for staged, _ in pages}

    rendered: dict[str, str] = {}
    for staged, parts in pages:
        if staged in rendered:
            raise BuildError(f"{staged} is staged twice")
        text = "\n".join(rewrite_part(md, source, staged, anchors) for source, md in parts)
        check_headings(staged, text)
        rendered[staged] = text
    check_nav(list(rendered))

    if os.path.exists(STAGING_DIR):
        shutil.rmtree(STAGING_DIR)
    for staged, text in rendered.items():
        out_path = os.path.join(STAGING_DIR, staged)
        os.makedirs(os.path.dirname(out_path), exist_ok=True)
        with open(out_path, "w", encoding="utf-8") as f:
            f.write(text)
    for media_dir in MEDIA_DIRS:
        shutil.copytree(os.path.join(REPO_ROOT, media_dir), os.path.join(STAGING_DIR, os.path.basename(media_dir)))

    print(f"staged {len(rendered)} pages and {', '.join(MEDIA_DIRS)} into {os.path.relpath(STAGING_DIR, REPO_ROOT)}")
    return len(rendered)


def watched_files() -> list[str]:
    files = ["README.md", "kirc-cli/README.md", "zensical.toml", "scripts/build-site.py", *SOURCE_PAGE_MAP]
    for media_dir in (LIBRARY_DIR, *MEDIA_DIRS):
        for root, _, names in os.walk(os.path.join(REPO_ROOT, media_dir)):
            files.extend(os.path.relpath(os.path.join(root, n), REPO_ROOT) for n in names)
    return sorted(set(files))


def snapshot() -> dict[str, float]:
    stamps = {}
    for rel in watched_files():
        try:
            stamps[rel] = os.stat(os.path.join(REPO_ROOT, rel)).st_mtime
        except FileNotFoundError:
            pass
    return stamps


def main(argv: list[str]) -> int:
    if any(a not in ("--watch",) for a in argv):
        print(__doc__, file=sys.stderr)
        return 2
    try:
        stage()
    except BuildError as e:
        print(f"error: {e}", file=sys.stderr)
        if "--watch" not in argv:
            return 1
    if "--watch" not in argv:
        return 0

    print("watching the sources, Ctrl+C to stop")
    last = snapshot()
    try:
        while True:
            time.sleep(1)
            current = snapshot()
            if current != last:
                last = current
                try:
                    stage()
                except BuildError as e:
                    print(f"error: {e}", file=sys.stderr)
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
