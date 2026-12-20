"""Reference model of the audio codec rewrite (AudioCodecRewriter.java is a port of it).

Works on the encodeURIComponent-encoded parameter value: pieces are split on %2B, each piece is
decoded only to classify it, untouched pieces are copied byte for byte, and only the audioCodec
run of the transcode target is replaced. Our own blocks are recognised by their exact shape and
re-generated on every pass, so a settings change between two hooks of the same URL can never
leave the chosen codec blocked.

The server checks of the patch design were run with this model's output. compare.py checks the
Java port against it byte for byte. Change both together.
"""
import re

PARAM = "X-Plex-Client-Profile-Extra="
KNOWN = ["ac3", "eac3", "aac", "mp3", "pcm", "dca", "truehd", "flac", "opus", "vorbis"]
ENCODABLE = ["ac3", "eac3", "aac", "mp3", "opus", "vorbis", "flac", "alac"]
CODEC_ADD = {"add-transcode-target-codec", "add-transcode-target-audio-codec",
             "append-transcode-target-codec", "append-transcode-target-audio-codec"}
_UNRES = set(b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()")


def enc(s):
    return "".join(chr(b) if b in _UNRES else "%%%02X" % b for b in s.encode())


def dec(s):
    out, i = bytearray(), 0
    while i < len(s):
        if s[i] == "%":
            out.append(int(s[i + 1:i + 3], 16)); i += 3
        else:
            out += s[i].encode(); i += 1
    return out.decode()


def parse(piece_dec):
    m = re.fullmatch(r"([A-Za-z-]+)\((.*)\)", piece_dec, re.S)
    if not m:
        return None
    pairs = [kv.partition("=")[::2] for kv in m.group(2).split("&")] if m.group(2) else []
    return m.group(1), pairs


def get(pairs, k):
    for a, b in pairs:
        if a.lower() == k.lower():
            return b
    return None


def block(c, ctx, proto):
    return ("add-limitation(scope=videoTranscodeTarget&scopeName=%s&scopeType=audioCodec&context=%s"
            "&protocol=%s&type=upperBound&name=audio.channels&value=0&onlyTranscodes=true)" % (c, ctx, proto))


# Context and protocol come from the target and never hold "&": any value is recognised.
OWN_BLOCK = re.compile(r"add-limitation\(scope=videoTranscodeTarget&scopeName=[a-z0-9]+&scopeType=audioCodec"
                       r"&context=[^&]+&protocol=[^&]+&type=upperBound&name=audio\.channels&value=0"
                       r"&onlyTranscodes=true\)")


def replace_list(piece_enc, key, new_list):
    # Replace the encoded run after "<key>%3D" up to the next %26 or ')'.
    m = re.search(r"(^|\(|%26)(" + key + r")%3D", piece_enc, re.I)
    start = m.end()
    end = min([x for x in (piece_enc.find("%26", start), piece_enc.rfind(")")) if x >= 0])
    return piece_enc[:start] + "%2C".join(new_list) + piece_enc[end:]


def rewrite_value(v, cfg):
    """cfg = dict(enabled=bool, order=[(codec, on)], allow_unoffered=bool)."""
    if not cfg["enabled"]:
        return v
    on = [c for c, o in cfg["order"] if o]
    off = {c for c, o in cfg["order"] if not o}
    pieces = re.split(r"%2[Bb]", v)
    out, targets = [], []
    for p in pieces:
        d = dec(p)
        if OWN_BLOCK.fullmatch(d):
            continue  # ours: regenerate below
        pr = parse(d)
        if pr is None:
            out.append(p); continue
        name, pairs = pr
        video = (get(pairs, "type") or "").lower() == "videoprofile"
        ac = get(pairs, "audioCodec")
        if name.lower() == "add-transcode-target" and video and ac is not None:
            ctx, proto = get(pairs, "context") or "all", get(pairs, "protocol") or "*"
            # The server compares context and protocol without regard to case.
            if any(t[0].lower() == ctx.lower() and t[1].lower() == proto.lower() for t in targets):
                out.append(p); continue  # PMS ignores later duplicates
            app = []
            for c in ac.lower().split(","):
                if c and c not in app:
                    app.append(c)
            known = [c for c in on if cfg["allow_unoffered"] or c in app]
            kept = known + [c for c in app if c not in KNOWN and c not in ENCODABLE]
            chosen = next((c for c in kept if c in ENCODABLE), None)
            if chosen is None:
                out.append(p); continue
            out.append(replace_list(p, "audioCodec", [enc(c) for c in kept]))
            targets.append((ctx, proto, chosen))
        elif name.lower() in CODEC_ADD and video and ac is not None:
            keep = [c for c in ac.split(",") if c.lower() not in off]
            if keep == ac.split(","):
                out.append(p)
            elif keep:
                out.append(replace_list(p, "audioCodec", [enc(c) for c in keep]))
            # else dropped: it would only add codecs that are off
        else:
            out.append(p)
    for ctx, proto, chosen in targets:
        for c in ENCODABLE:
            if c != chosen:
                out.append(enc(block(c, ctx, proto)))
    if not targets:
        return v
    return "%2B".join(out)


def rewrite_url(url, cfg):
    i = 0
    while True:
        j = url.find(PARAM, i)
        if j < 0:
            return url
        if j == 0 or url[j - 1] not in "?&":
            i = j + 1; continue
        s = j + len(PARAM)
        e = len(url)
        for ch in "&#":
            k = url.find(ch, s)
            if k >= 0:
                e = min(e, k)
        new = rewrite_value(url[s:e], cfg)
        url = url[:s] + new + url[e:]
        i = s + len(new)
