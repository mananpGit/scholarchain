"""A small, strict YAML-subset reader for datasets/dataset-manifest.yaml.

Owner: dataset-engineer. PyYAML is not available on the reference machine and the
tests must run with ``python3 -I`` (stdlib only), so the manifest is limited to
this subset, which is still valid YAML 1.2 for any standard parser:

* block mappings (``key: value``) and block sequences (``- item``, including
  ``- key: value`` mappings), two-space indentation, no tabs;
* scalars: double-quoted (JSON-style escapes), single-quoted (``''`` escape),
  plain (``null``/``~``, ``true``/``false``, integers, floats, else string);
* empty flow collections ``[]`` and ``{}``, and single-line flow sequences of
  scalars, for example ``[a, "b", 3]``;
* block scalars ``|``, ``|-``, ``>``, ``>-``;
* full-line comments and `` #`` trailing comments outside quotes.

Duplicate keys, tabs, anchors, aliases, tags and multi-document streams raise
``YamlSubsetError``, which keeps the manifest unambiguous.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from typing import Any


class YamlSubsetError(ValueError):
    pass


@dataclass
class _Line:
    no: int
    indent: int
    text: str  # content without indentation and trailing comment
    raw: str   # full raw line (for block scalars)


_KEY_RE = re.compile(r'^("(?:[^"\\]|\\.)*"|\'(?:[^\']|\'\')*\'|[^\s#\'"\[\]{},&*!|>%@`-][^:#]*?|-[^\s:#][^:#]*?)'
                     r':(?:\s+(.*))?$')
_INT_RE = re.compile(r"^[-+]?\d+$")
_FLOAT_RE = re.compile(r"^[-+]?(\d+\.\d*|\.\d+|\d+(\.\d*)?[eE][-+]?\d+)$")


def _strip_comment(s: str) -> str:
    out, q, i = [], None, 0
    while i < len(s):
        c = s[i]
        if q:
            out.append(c)
            if q == '"' and c == "\\" and i + 1 < len(s):
                out.append(s[i + 1])
                i += 1
            elif c == q:
                q = None
        elif c in "\"'" and (not out or out[-1] in " [,:{" or "".join(out).strip() == ""):
            q = c
            out.append(c)
        elif c == "#" and (not out or out[-1] in " \t"):
            break
        else:
            out.append(c)
        i += 1
    return "".join(out).rstrip()


def _scalar(tok: str, no: int) -> Any:
    t = tok.strip()
    if t == "":
        return None
    if t[0] in "&*!%@`":
        raise YamlSubsetError(f"line {no}: anchors/aliases/tags not supported: {t!r}")
    if t.startswith('"'):
        if not t.endswith('"') or len(t) < 2:
            raise YamlSubsetError(f"line {no}: unterminated double-quoted string")
        try:
            return json.loads(t)
        except json.JSONDecodeError as e:
            raise YamlSubsetError(f"line {no}: bad double-quoted string: {e}") from e
    if t.startswith("'"):
        if not t.endswith("'") or len(t) < 2:
            raise YamlSubsetError(f"line {no}: unterminated single-quoted string")
        return t[1:-1].replace("''", "'")
    if t == "[]":
        return []
    if t == "{}":
        return {}
    if t.startswith("["):
        if not t.endswith("]"):
            raise YamlSubsetError(f"line {no}: multi-line flow sequences not supported")
        inner = t[1:-1]
        items, cur, q = [], [], None
        for c in inner:
            if q:
                cur.append(c)
                if c == q:
                    q = None
            elif c in "\"'":
                q = c
                cur.append(c)
            elif c in "[]{}":
                raise YamlSubsetError(f"line {no}: nested flow collections not supported")
            elif c == ",":
                items.append("".join(cur))
                cur = []
            else:
                cur.append(c)
        if "".join(cur).strip():
            items.append("".join(cur))
        return [_scalar(x, no) for x in items]
    if t.startswith("{"):
        raise YamlSubsetError(f"line {no}: non-empty flow mappings not supported")
    if t in ("null", "~", "Null", "NULL"):
        return None
    if t in ("true", "True", "TRUE"):
        return True
    if t in ("false", "False", "FALSE"):
        return False
    if _INT_RE.match(t):
        return int(t)
    if _FLOAT_RE.match(t):
        return float(t)
    if ": " in t or t.endswith(":"):
        raise YamlSubsetError(f"line {no}: plain scalar contains ': '; quote it: {t!r}")
    return t


class _Parser:
    def __init__(self, text: str):
        self.lines: list[_Line] = []
        for no, raw in enumerate(text.splitlines(), 1):
            if "\t" in raw[: len(raw) - len(raw.lstrip(" \t"))]:
                raise YamlSubsetError(f"line {no}: tab indentation")
            stripped = raw.strip()
            if stripped in ("---", "...") and no > 1:
                raise YamlSubsetError(f"line {no}: multi-document streams not supported")
            if stripped == "---":
                continue
            content = _strip_comment(raw.lstrip(" "))
            self.lines.append(_Line(no, len(raw) - len(raw.lstrip(" ")), content, raw))
        self.i = 0

    def _skip_blank(self) -> None:
        while self.i < len(self.lines) and self.lines[self.i].text == "":
            self.i += 1

    def parse(self) -> Any:
        self._skip_blank()
        if self.i >= len(self.lines):
            return None
        v = self._block(self.lines[self.i].indent)
        self._skip_blank()
        if self.i < len(self.lines):
            ln = self.lines[self.i]
            raise YamlSubsetError(f"line {ln.no}: unexpected content at indent {ln.indent}")
        return v

    def _block(self, indent: int) -> Any:
        self._skip_blank()
        ln = self.lines[self.i]
        if ln.text == "-" or ln.text.startswith("- "):
            return self._seq(indent)
        return self._map(indent)

    def _block_scalar(self, parent_indent: int, style: str) -> str:
        chunks: list[str] = []
        block_indent = None
        while self.i < len(self.lines):
            ln = self.lines[self.i]
            if ln.raw.strip() == "":
                chunks.append("")
                self.i += 1
                continue
            if ln.indent <= parent_indent:
                break
            if block_indent is None:
                block_indent = ln.indent
            chunks.append(ln.raw[block_indent:])
            self.i += 1
        while chunks and chunks[-1] == "":
            chunks.pop()
        if style.startswith(">"):
            text, para = [], []
            for c in chunks:
                if c == "":
                    text.append(" ".join(para))
                    para = []
                else:
                    para.append(c.strip())
            text.append(" ".join(para))
            body = "\n".join(text)
        else:
            body = "\n".join(chunks)
        return body if style.endswith("-") else body + "\n"

    def _value_after_key(self, rest: str | None, indent: int, no: int) -> Any:
        if rest is not None and rest.strip() in ("|", "|-", ">", ">-"):
            self.i += 1
            return self._block_scalar(indent, rest.strip())
        if rest is not None and rest.strip() != "":
            self.i += 1
            return _scalar(rest, no)
        self.i += 1
        self._skip_blank()
        if self.i >= len(self.lines):
            return None
        nxt = self.lines[self.i]
        if nxt.indent > indent:
            return self._block(nxt.indent)
        if nxt.indent == indent and (nxt.text == "-" or nxt.text.startswith("- ")):
            return self._seq(indent)
        return None

    def _map(self, indent: int) -> dict[str, Any]:
        out: dict[str, Any] = {}
        while True:
            self._skip_blank()
            if self.i >= len(self.lines):
                return out
            ln = self.lines[self.i]
            if ln.indent < indent:
                return out
            if ln.indent > indent:
                raise YamlSubsetError(f"line {ln.no}: unexpected indentation")
            if ln.text == "-" or ln.text.startswith("- "):
                return out
            m = _KEY_RE.match(ln.text)
            if not m:
                raise YamlSubsetError(f"line {ln.no}: expected 'key: value', got {ln.text!r}")
            key = _scalar(m.group(1), ln.no) if m.group(1)[0] in "\"'" else m.group(1).strip()
            if not isinstance(key, str):
                key = str(key)
            if key in out:
                raise YamlSubsetError(f"line {ln.no}: duplicate key {key!r}")
            out[key] = self._value_after_key(m.group(2), indent, ln.no)

    def _seq(self, indent: int) -> list[Any]:
        out: list[Any] = []
        while True:
            self._skip_blank()
            if self.i >= len(self.lines):
                return out
            ln = self.lines[self.i]
            if ln.indent != indent or not (ln.text == "-" or ln.text.startswith("- ")):
                if ln.indent > indent:
                    raise YamlSubsetError(f"line {ln.no}: unexpected indentation in sequence")
                return out
            item = ln.text[1:].lstrip(" ")
            if item == "":
                self.i += 1
                self._skip_blank()
                out.append(self._block(self.lines[self.i].indent) if self.i < len(self.lines)
                           and self.lines[self.i].indent > indent else None)
                continue
            offset = len(ln.text) - len(item)
            if _KEY_RE.match(item) and item[0] not in "\"'[{":
                self.lines[self.i] = _Line(ln.no, indent + offset, item, ln.raw)
                out.append(self._map(indent + offset))
            elif item.strip() in ("|", "|-", ">", ">-"):
                self.i += 1
                out.append(self._block_scalar(indent, item.strip()))
            else:
                out.append(_scalar(item, ln.no))
                self.i += 1


def loads(text: str) -> Any:
    return _Parser(text).parse()


def load_file(path) -> Any:
    with open(path, encoding="utf-8") as fh:
        return loads(fh.read())
