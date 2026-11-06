"""Minimal, dependency-free reader for dblp.xml fragments.

Owner: dataset-engineer. The upstream file is ISO-8859-1 XML whose named
character entities (``&uuml;`` and similar) are declared in the external
``dblp.dtd``. ElementTree cannot load external DTDs, so each record is parsed
after rewriting named entities to numeric references using the HTML entity
table, which is a superset of the dblp.dtd entity list.

This module is a reference reader for sample validation and sampling only. It
is not the production parser; hadoop-engineer owns parsing at scale.
"""

from __future__ import annotations

import html.entities
import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field

RECORD_TAGS = ("article", "inproceedings", "proceedings", "book", "incollection",
               "phdthesis", "mastersthesis", "www", "person", "data")
_RECORD_RE = re.compile(
    r"<(" + "|".join(RECORD_TAGS) + r")\s[^>]*>.*?</\1>", re.DOTALL)
_ENTITY_RE = re.compile(r"&([A-Za-z][A-Za-z0-9]*);")
_XML_BUILTIN = {"amp", "lt", "gt", "quot", "apos"}
HOMONYM_SUFFIX_RE = re.compile(r"^(.*\S)\s+(\d{4})$")


def _entity_sub(m: re.Match[str]) -> str:
    name = m.group(1)
    if name in _XML_BUILTIN:
        return m.group(0)
    cp = html.entities.name2codepoint.get(name)
    if cp is None:
        raise ValueError(f"unknown entity &{name};")
    return f"&#{cp};"


def resolve_entities(text: str) -> str:
    return _ENTITY_RE.sub(_entity_sub, text)


@dataclass
class DblpRecord:
    tag: str
    key: str
    mdate: str
    publtype: str | None
    raw: str                 # exact source text of the record (latin-1 decoded)
    offset: int              # character offset in the source text
    authors: list[tuple[str, str | None]] = field(default_factory=list)  # (name, orcid)
    editors: list[tuple[str, str | None]] = field(default_factory=list)
    title: str | None = None
    year: str | None = None
    venue: str | None = None
    ees: list[str] = field(default_factory=list)
    crossref: str | None = None

    @property
    def dois(self) -> list[str]:
        out = []
        for ee in self.ees:
            m = re.match(r"^https?://(dx\.)?doi\.org/(10\.\S+)$", ee.strip(), re.IGNORECASE)
            if m:
                out.append(m.group(2).lower())
        return out

    @property
    def people(self) -> list[tuple[str, str | None]]:
        return self.authors + self.editors


def _text(el: ET.Element) -> str:
    return "".join(el.itertext()).strip()


def parse_record(raw: str, offset: int = 0) -> DblpRecord:
    el = ET.fromstring(resolve_entities(raw))
    rec = DblpRecord(tag=el.tag, key=el.get("key", ""), mdate=el.get("mdate", ""),
                     publtype=el.get("publtype"), raw=raw, offset=offset)
    for child in el:
        t = child.tag
        if t == "author":
            rec.authors.append((_text(child), child.get("orcid")))
        elif t == "editor":
            rec.editors.append((_text(child), child.get("orcid")))
        elif t == "title" and rec.title is None:
            rec.title = _text(child)
        elif t == "year" and rec.year is None:
            rec.year = _text(child)
        elif t in ("journal", "booktitle", "school", "publisher") and rec.venue is None:
            rec.venue = _text(child)
        elif t == "ee":
            rec.ees.append(_text(child))
        elif t == "crossref" and rec.crossref is None:
            rec.crossref = _text(child)
    return rec


def iter_records(text: str):
    """Yield complete records from a (possibly truncated) dblp.xml text.

    A record cut off by a byte-range boundary has no closing tag, so the regex
    never matches it and it is dropped.
    """
    for m in _RECORD_RE.finditer(text):
        yield parse_record(m.group(0), m.start())


_KEY_ATTR_RE = re.compile(r'\skey="([^"]*)"')


def record_key(raw: str) -> str:
    """The @key of a raw record's opening tag without a full XML parse ('' when absent)."""
    m = _KEY_ATTR_RE.search(raw[: raw.find(">") + 1])
    return m.group(1) if m else ""


class StreamScan:
    """Split a stream of decompressed dblp.xml bytes into complete records, in dump order.

    ``records(chunks)`` yields ``(tag, raw, offset)`` with the same regex as ``iter_records`` but
    without parsing, so a multi-gigabyte dump can be scanned in bounded memory. A record that
    straddles a chunk boundary is carried over until its closing tag arrives. After the stream ends,
    ``total_chars`` is the decompressed length, ``head`` the first 4096 characters, and
    ``trailing_chars`` the characters left after the last complete record.
    """

    def __init__(self) -> None:
        self.total_chars = 0
        self.head = ""
        self.trailing_chars = 0

    def records(self, chunks):
        buf, base = "", 0
        for chunk in chunks:
            text = chunk.decode("latin-1")  # single-byte, so a chunk boundary never splits a character
            if len(self.head) < 4096:
                self.head = (self.head + text)[:4096]
            self.total_chars += len(text)
            buf += text
            last = 0
            for m in _RECORD_RE.finditer(buf):
                yield m.group(1), m.group(0), base + m.start()
                last = m.end()
            buf, base = buf[last:], base + last
        self.trailing_chars = len(buf)


def split_homonym(name: str) -> tuple[str, str | None]:
    """'Wei Wang 0001' -> ('Wei Wang', '0001'); 'Wei Wang' -> ('Wei Wang', None)."""
    m = HOMONYM_SUFFIX_RE.match(name)
    return (m.group(1), m.group(2)) if m else (name, None)
