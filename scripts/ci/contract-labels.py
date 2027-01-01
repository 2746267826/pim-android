#!/usr/bin/env python3
"""Check open PR module claims for related work across the three PIM repositories."""

import argparse
import base64
import json
import re
import subprocess
from urllib.parse import urlsplit


REPOSITORIES = ("pim-api", "pim-android", "pim-windows")
PREFIX = "contract:"
WORK_ORDER = re.compile(r"(?<![\w-])WO-\d{8}-[A-Z0-9]{2,}(?![\w-])", re.IGNORECASE)
MODULE_PATH = re.compile(r"^(?:contract/(?:modules|locks)|scripts/contract/operations)/([a-z0-9-]+)\.json$")
MODULE_NAME = re.compile(r"^[a-z0-9-]+$")


def run_gh(*args):
    return json.loads(subprocess.check_output(["gh", "api", *args], text=True, encoding="utf-8"))


def work_order(pull):
    matches = {match.upper() for item in (pull.get("title"), pull.get("body"))
               if item for match in WORK_ORDER.findall(item)}
    return next(iter(matches)) if len(matches) == 1 else None


def routing_change_claims(base, head):
    """Map local routing changes to modules and global changes to every module."""
    try:
        if not isinstance(base, dict) or not isinstance(head, dict):
            raise ValueError("routing document is not an object")
        if set(base) != {"schemaVersion", "fallbackPath", "modules"} or \
                set(head) != {"schemaVersion", "fallbackPath", "modules"}:
            raise ValueError("routing document has an unknown shape")
        if type(base["schemaVersion"]) is not int or type(head["schemaVersion"]) is not int:
            raise ValueError("routing schemaVersion is not an integer")
        if not isinstance(base["fallbackPath"], str) or not isinstance(head["fallbackPath"], str):
            raise ValueError("routing fallbackPath is not a string")
        base_modules = base["modules"]
        head_modules = head["modules"]
        if not isinstance(base_modules, dict) or not isinstance(head_modules, dict):
            raise ValueError("routing modules is not an object")
        for modules in (base_modules, head_modules):
            if any(
                not isinstance(name, str) or not MODULE_NAME.fullmatch(name) or
                not isinstance(prefixes, list) or
                any(not isinstance(prefix, str) for prefix in prefixes)
                for name, prefixes in modules.items()
            ):
                raise ValueError("routing module entry is invalid")
        module_names = base_modules.keys() | head_modules.keys()
        if base["schemaVersion"] != head["schemaVersion"] or \
                base["fallbackPath"] != head["fallbackPath"]:
            return module_names or {"shared"}
        return {
            name for name in module_names
            if base_modules.get(name) != head_modules.get(name)
        }
    except (KeyError, TypeError, ValueError):
        return {"shared"}


def routing_change_claims_from_sources(read_base, read_head):
    try:
        return routing_change_claims(read_base(), read_head())
    except Exception:
        return {"shared"}


def changed_claims(filenames, routing_claims=None):
    claims = set()
    for filename in filenames:
        if filename in {"contract/shared.json", "contract/locks/shared.json"}:
            claims.add("shared")
        elif filename == "contract/routing.json":
            claims.update({"shared"} if routing_claims is None else routing_claims)
        elif filename == "contract/fallback.json":
            claims.add("fallback")
        elif match := MODULE_PATH.fullmatch(filename):
            claims.add(match[1])
    return claims


def labels(pull):
    return {label["name"].removeprefix(PREFIX)
            for label in pull["labels"] if label["name"].startswith(PREFIX)}


def conflicts(current, claims, open_pulls):
    own_group = work_order(current)
    own_url = current["html_url"]
    return [(pull["html_url"], sorted(claims & labels(pull)))
            for pull in open_pulls
            if pull["html_url"] != own_url and labels(pull) & claims
            and (not own_group or work_order(pull) != own_group)]


def all_open_pulls(owner):
    return [pull for repo in REPOSITORIES
            for page in run_gh("--paginate", "--slurp",
                               f"repos/{owner}/{repo}/pulls?state=open&per_page=100")
            for pull in page]


def source_read_count(current):
    total = current["changed_files"]
    if total > 3000:
        raise SystemExit("The GitHub files API cannot inspect all paths in this PR")
    return total


def routing_at_ref(repo, ref):
    response = run_gh(f"repos/{repo}/contents/contract/routing.json?ref={ref}")
    if response.get("encoding") != "base64" or not isinstance(response.get("content"), str):
        raise ValueError("GitHub did not return an encoded routing file")
    content = base64.b64decode(response["content"]).decode("utf-8")
    return json.loads(content)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True)
    parser.add_argument("--pr", type=int, required=True)
    args = parser.parse_args()
    owner, name = args.repo.split("/")
    if owner != "2746267826" or name not in REPOSITORIES or args.pr <= 0:
        parser.error("Expected a PIM repository and positive PR number")
    base = f"repos/{args.repo}/pulls/{args.pr}"
    current = run_gh(base)
    files = run_gh("--paginate", "--slurp", f"{base}/files?per_page=100")
    if sum(len(page) for page in files) != source_read_count(current):
        parser.error("The PR changed while reading claims. Re-run the check")
    filenames = [name for page in files for file in page
                 for name in (file["filename"], file.get("previous_filename", ""))]
    routing_claims = None
    if "contract/routing.json" in filenames:
        routing_claims = routing_change_claims_from_sources(
            lambda: routing_at_ref(args.repo, current["base"]["sha"]),
            lambda: routing_at_ref(args.repo, current["head"]["sha"]),
        )
    claims = changed_claims(filenames, routing_claims)
    if not claims:
        return
    observed = run_gh(base)
    if observed["head"]["sha"] != current["head"]["sha"] or observed["base"]["sha"] != current["base"]["sha"]:
        parser.error("The PR head changed while reading claims. Re-run the check")
    current = observed
    if not work_order(current):
        parser.error("Add exactly one WO-YYYYMMDD-<ticket> work order to the title or body")
    missing = claims - labels(current)
    if missing:
        parser.error(f"Add module labels before merging: {', '.join(PREFIX + key for key in sorted(missing))}")
    collisions = conflicts(current, claims, all_open_pulls(owner))
    for url, modules in collisions:
        readable = urlsplit(url).path
        print(f"::error::Module claim collision for {', '.join(modules)} on {readable}")
    if collisions:
        raise SystemExit(1)
    print(f"Checked module claims for {work_order(current)}: {', '.join(sorted(claims))}")


if __name__ == "__main__":
    main()
