"""Read the literal subset of Kotlin used by Ramblr's downloadable model catalogs."""

from __future__ import annotations

from dataclasses import dataclass
import re


class CatalogError(ValueError):
    pass


@dataclass(frozen=True)
class Pin:
    archive: str
    url: str
    digest: str
    size: int | None
    kind: str
    repo: str
    revision: str
    path: str


ROOTS = {"MODEL_CATALOG", "STREAMING_MODEL_CATALOG", "LOCAL_CLEANUP_MODEL_CATALOG", "VAD_MODEL_CATALOG"}
SHA = r"[0-9a-f]{64}"
REV = r"[0-9a-f]{40}"
SEGMENT = r"[A-Za-z0-9_][A-Za-z0-9_.-]*"
REPO = rf"{SEGMENT}/{SEGMENT}"
FILE = rf"{SEGMENT}(?:/{SEGMENT})*"
GITHUB_BASE = rf"https://github\.com/({REPO})/releases/download/({SEGMENT})"
HF_URL = rf"https://huggingface\.co/({REPO})/resolve/(main|{REV})/({FILE})"
TOKEN = re.compile(r'/\*.*?\*/|//[^\n]*|"""[\s\S]*?"""|"(?:\\.|[^"\n\\])*"|`[^`\r\n]+`|\s+|\w+|.', re.S)
IDENTIFIER = re.compile(r"\w+|`[^`\r\n]+`")
VISIBILITY = {"private", "internal", "public", "protected"}
PROPERTY_MODIFIERS = VISIBILITY | {"abstract", "actual", "const", "expect", "external", "final", "inline",
                                   "lateinit", "open", "override"}
FIELDS = ("name", "archive", "sizeMb", "quality", "recommended", "sha256", "isStreaming",
          "isLocalCleanup", "sourceUrl", "fileName", "streamingModelType", "localSystemPrompt",
          "isVadModel", "license", "files")
SIZE = re.compile(
    r"exact\s+([\d,]+)-byte (?:tar\.bz2|asset)|"
    r"sidecar\) -> ([\d,]+) bytes|"
    r"same discipline as every other catalog entry -- ([\d,]+) bytes|"
    r"Decimal MB \(([\d,]+) bytes / 1e6\)"
)


def require(condition, message):
    if not condition:
        raise CatalogError(message)


def literal(tokens, pattern=r'[^"\\$\r\n]{1,512}'):
    require(len(tokens) == 1 and re.fullmatch(f'"({pattern})"', tokens[0]), "expected literal string")
    return tokens[0][1:-1]


def integer(tokens):
    require(len(tokens) == 1 and re.fullmatch(r"[1-9][0-9]{0,9}", tokens[0]), "expected positive integer")
    return int(tokens[0])


def before_group(tokens, end, opening, closing):
    """Walk back over one balanced token group if it ends here."""
    if not end or tokens[end - 1] != closing:
        return end
    depth = 1
    for index in range(end - 2, -1, -1):
        if tokens[index] == closing:
            depth += 1
        elif tokens[index] == opening:
            depth -= 1
            if depth == 0:
                return index
    return end


def named_model_start(tokens, val):
    start = val - 1 if val and tokens[val - 1] in VISIBILITY else val
    require(not start or tokens[start - 1] not in PROPERTY_MODIFIERS, "unsupported Model property modifiers")

    # Reject annotations ahead of the supported visibility modifier or val. Recognize
    # the end of an annotation without consuming a preceding ordinary Kotlin call.
    prefix = before_group(tokens, start, "[", "]")
    if prefix == start:
        prefix = before_group(tokens, start, "(", ")")
        prefix = before_group(tokens, prefix, "<", ">")
        if prefix and IDENTIFIER.fullmatch(tokens[prefix - 1]):
            prefix -= 1
            while prefix >= 2 and tokens[prefix - 1] == "." and IDENTIFIER.fullmatch(tokens[prefix - 2]):
                prefix -= 2
    if prefix >= 2 and tokens[prefix - 1] == ":" and IDENTIFIER.fullmatch(tokens[prefix - 2]):
        prefix -= 2
    require(not prefix or tokens[prefix - 1] != "@", "unsupported Model property annotation")
    return start


def arguments(tokens, start, name):
    """Read a call, splitting only at its outer commas and retaining nested calls."""
    require(tokens[start:start + 2] == [name, "("], f"expected {name}(...)")
    args, depth, begin = [], 0, start + 2
    for index in range(begin, len(tokens)):
        token = tokens[index]
        if token == ")" and depth == 0:
            if index > begin:
                args.append(tokens[begin:index])
            return args, index + 1
        if token == "," and depth == 0:
            require(index > begin, "empty argument")
            args.append(tokens[begin:index])
            begin = index + 1
        elif token == "(":
            depth += 1
        elif token == ")":
            depth -= 1
    raise CatalogError("unclosed Kotlin call")


def fields(args, names, positional):
    values = {}
    named = False
    for index, arg in enumerate(args):
        if arg[1:2] == ["="]:
            name, value = arg[0], arg[2:]
            named = True
        else:
            require(not named and index < positional, "unexpected positional argument")
            name, value = names[index], arg
        require(name in names and name not in values and value, "unknown, duplicate or empty Kotlin field")
        values[name] = value
    return values


def make_pin(archive, url, digest, size):
    match = re.fullmatch(HF_URL, url)
    if match:
        repo, revision, path = match.groups()
        kind = "hf-head" if revision == "main" else "hf-tree"
        return Pin(archive, url, digest, size, kind, repo, revision, path)
    match = re.fullmatch(GITHUB_BASE + rf"/({SEGMENT})", url)
    require(match, "unsupported download URL shape")
    repo, tag, path = match.groups()
    return Pin(archive, url, digest, size, "github", repo, tag, path)


def model_pins(args, comments, base):
    data = fields(args, FIELDS, 4)
    require(set(FIELDS[:4]) <= data.keys(), "incomplete Model constructor")
    literal(data["name"])
    archive = literal(data["archive"], SEGMENT)
    integer(data["sizeMb"])
    literal(data["quality"])
    for flag in ("recommended", "isStreaming", "isLocalCleanup", "isVadModel"):
        require(data.get(flag, ["false"]) in (["true"], ["false"]), "expected literal model flag")
    if "streamingModelType" in data:
        literal(data["streamingModelType"], SEGMENT)
    if "localSystemPrompt" in data:
        prompt = data["localSystemPrompt"]
        require(prompt == ["MUMBLE_CLEANUP_SYSTEM_PROMPT"] or
                len(prompt) == 1 and prompt[0].startswith('"'), "unsupported localSystemPrompt")
    if "license" in data:
        license_tokens = data["license"]
        if len(license_tokens) == 1:
            require(re.fullmatch(r"[A-Z][A-Z0-9_]*", license_tokens[0]), "unsupported license")
        else:
            parts, end = arguments(license_tokens, 0, "ModelLicense")
            require(end == len(license_tokens) and len(parts) == 3, "unsupported license")
            literal(parts[0])
            literal(parts[1])
            require(parts[2] in (["isFree", "=", "true"], ["isFree", "=", "false"]), "unsupported license")
    single_flags = (data.get("isLocalCleanup"), data.get("isVadModel"))
    require(single_flags.count(["true"]) <= 1, "conflicting single-file model kinds")
    single = ["true"] in single_flags
    if "files" in data:
        require(not single and not {"sha256", "sourceUrl", "fileName"} & data.keys(),
                "ambiguous multi-file source")
        entries, end = arguments(data["files"], 0, "listOf")
        require(entries and end == len(data["files"]), "unsupported pinned file list")
        pins = []
        for entry in entries:
            parts, end = arguments(entry, 0, "PinnedFile")
            require(end == len(entry), "unsupported pinned file expression")
            file = fields(parts, ("path", "url", "sha256", "size"), 4)
            require(len(file) == 4, "incomplete PinnedFile")
            pin = make_pin(archive, literal(file["url"]), literal(file["sha256"], SHA), integer(file["size"]))
            require(pin.kind == "hf-tree" and pin.path == literal(file["path"], FILE),
                    "expected matching path and immutable HF revision")
            pins.append(pin)
        require(len({(p.repo, p.revision) for p in pins}) == 1, "mixed revisions in pinned file list")
        return pins

    require("sha256" in data, "model has no SHA-256 pin")
    size = None
    comments = "\n".join(match[0] for match in TOKEN.finditer(comments) if match[0].startswith(("//", "/*")))
    comments = re.sub(r"(?m)^\s*(?://|\*) ?", " ", comments)
    exact = {int(next(group for group in match if group).replace(",", "")) for match in SIZE.findall(comments)}
    require(len(exact) <= 1, "conflicting exact byte counts documented for model")
    if exact:
        size = exact.pop()
    if single:
        require("fileName" in data and "sourceUrl" in data, "incomplete single-file source")
        literal(data["fileName"], SEGMENT)
    else:
        require("fileName" not in data, "archive has a single-file override")
    if "sourceUrl" in data:
        url = literal(data["sourceUrl"])
    else:
        require(base, "archive has no GitHub base URL")
        url = f"{base}/{archive}.tar.bz2"
    pin = make_pin(archive, url, literal(data["sha256"], SHA), size)
    require(single or pin.kind == "github" and pin.path.endswith(".tar.bz2"), "unsupported archive source")
    return [pin]


def parse_catalog(source, *, staged=False):
    matches = [m for m in TOKEN.finditer(source) if not (m[0].isspace() or m[0].startswith(("//", "/*")))]
    tokens = [m[0] for m in matches]
    bases = [i for i, token in enumerate(tokens) if token == "BASE_URL" and i > 0 and tokens[i - 1] == "val"]
    base = None
    if bases:
        require(len(bases) == 1 and tokens[bases[0] + 1] == "=", "unsupported BASE_URL declaration")
        base = literal(tokens[bases[0] + 2:bases[0] + 3], GITHUB_BASE)
        require(tokens[bases[0] + 3:bases[0] + 5] == ["private", "const"], "unsupported BASE_URL expression")
    if not staged:
        require(base and tokens.count('"$BASE_URL/${model.archive}.tar.bz2"') == 1 and
                re.search(r'val url\s*=\s*model\.sourceUrl\s*\?:\s*"\$BASE_URL/\$\{model\.archive\}\.tar\.bz2"', source),
                "unsupported default download URL expression")

    def comments(start, model, end):
        prior = matches[start - 1].end() if start else 0
        return source[prior:matches[model].start()] + source[matches[model].start():matches[end - 1].end()]

    def end_of_declaration(end):
        require(end == len(tokens) or tokens[end] in VISIBILITY | {"val", "const", "sealed", "object", ";", "}"},
                "unsupported expression following catalog declaration")

    refs, catalogs, covered = {}, {}, set()
    for i, token in enumerate(tokens):
        if token != "val" or i + 2 >= len(tokens):
            continue
        name = tokens[i + 1]
        if name.endswith("_CATALOG") or name in ROOTS:
            require(name in ROOTS and name not in catalogs and tokens[i + 2] == "=",
                    "unsupported Kotlin catalog declaration")
            args, end = arguments(tokens, i + 3, "listOf")
            end_of_declaration(end)
            offset = i + 5
            entries = []
            for arg in args:
                if arg[0] == "Model":
                    parts, stop = arguments(arg, 0, "Model")
                    require(stop == len(arg), "unsupported catalog entry expression")
                    entries.append(model_pins(parts, comments(offset, offset, offset + stop), base))
                    covered.add(offset)
                else:
                    require(len(arg) == 1, "unsupported catalog entry")
                    entries.append(arg[0])
                offset += len(arg) + 1
            require(entries, "empty Kotlin catalog")
            catalogs[name] = entries
        elif tokens[i + 2:i + 5] == ["=", "Model", "("]:
            require(name not in refs, "duplicate Model declaration")
            parts, end = arguments(tokens, i + 3, "Model")
            end_of_declaration(end)
            start = named_model_start(tokens, i)
            refs[name] = model_pins(parts, comments(start, i + 3, end), base)
            covered.add(i + 3)

    calls = {i for i, token in enumerate(tokens) if token == "Model" and tokens[i + 1:i + 2] == ["("]
             and (i == 0 or tokens[i - 1] != "class")}
    require(calls == covered, "unrecognized Model construction")
    require(set(catalogs) == ROOTS if not staged else bool(catalogs), "missing downloadable Kotlin catalog")
    used, pins, archives = set(), [], set()
    for entries in catalogs.values():
        for entry in entries:
            if isinstance(entry, str):
                require(entry in refs and entry not in used, "unknown or duplicate Model reference")
                used.add(entry)
                entry = refs[entry]
            archive = entry[0].archive
            require(archive not in archives, "duplicate model archive")
            archives.add(archive)
            pins.extend(entry)
    require(used == refs.keys(), "Model declaration omitted from catalogs")
    require(0 < len(pins) <= 64 and len({p.url for p in pins}) == len(pins),
            "empty, oversized or duplicate source inventory")
    return pins
