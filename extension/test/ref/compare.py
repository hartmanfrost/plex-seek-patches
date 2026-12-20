"""Writes the expected results of the reference model for the Java tests.

    python3 -I compare.py golden <resources dir>
        Writes <resources dir>/golden.tsv: the encoded inputs and the rewritten values of the
        three real profile strings for a few lists. Committed; read by AudioCodecRewriterTest.

    python3 -I compare.py cases <resources dir> <cases file> [seed]
        Writes a large set of cases (URL, list, switches, SHA-256 of the expected URL) for the
        byte-for-byte comparison of the Java port with the model:
            ./gradlew testExtension -PrefCases=<cases file>
        Covers every ordered choice of the codecs each real string offers, random full lists
        with allowUnoffered, two passes with different lists, and synthetic edge cases.

Runs with the standard library only.
"""
import hashlib
import itertools
import os
import random
import sys

# No __pycache__ next to the model in the source tree.
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import audio_codec_ref as R  # noqa: E402

PROFILES = ["tv-next-player", "tv-legacy-player", "phone"]

GOLDEN_LISTS = [
    ("default", "ac3,eac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis", False),
    ("eac3-first", "eac3,ac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis", False),
    ("aac-only", "aac,-ac3,-eac3,-mp3,-pcm,-dca,-truehd,-flac,-opus,-vorbis", False),
    ("unoffered", "dca,truehd,ac3,eac3,aac,mp3,pcm,flac,opus,vorbis", True),
]


def cfg(order, enabled=True, allow=False):
    return dict(enabled=enabled, allow_unoffered=allow,
                order=[(t.lstrip("-"), not t.startswith("-")) for t in order.split(",")])


def rewrite(url, c):
    # The Java port returns its input on any error.
    try:
        return R.rewrite_url(url, c)
    except Exception:
        return url


def sha(s):
    return hashlib.sha256(s.encode("utf-8")).hexdigest()


def load(resources):
    out = {}
    for name in PROFILES:
        with open(os.path.join(resources, "profile-extra", name + ".txt"), encoding="utf-8") as f:
            out[name] = f.read().strip()
    return out


def golden(resources):
    profiles = load(resources)
    lines = []
    for name in PROFILES:
        e = R.enc(profiles[name])
        lines.append("\t".join([name, "input", "-", "0", e]))
        for label, order, allow in GOLDEN_LISTS:
            lines.append("\t".join([name, label, order, "1" if allow else "0",
                                    R.rewrite_value(e, cfg(order, allow=allow))]))
    with open(os.path.join(resources, "golden.tsv"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")


def wrappers(value):
    base = "https://pms.example:32400"
    q = ("directPlay=0&directStream=1&directStreamAudio=1&protocol=hls&fastSeek=1&hasMDE=1"
         "&path=%2Flibrary%2Fmetadata%2F42&session=0b5f&mediaIndex=0&partIndex=0&location=lan")
    tail = "&X-Plex-Client-Profile-Name=Generic&X-Plex-Platform=Android"
    return [
        base + "/video/:/transcode/universal/decision?" + q + "&X-Plex-Client-Profile-Extra=" + value + tail
        + "&X-Plex-Token=xxxxxxxxxxxxxxxxxxxx",
        base + "/video/:/transcode/universal/start.m3u8?" + q + "&X-Plex-Client-Profile-Extra=" + value + tail,
        base + "/video/:/transcode/universal/start.mkv?X-Plex-Client-Profile-Extra=" + value,
        "provider://tv.plex.provider.vod/start?X-Plex-Client-Profile-Extra=" + value + "#t=10",
    ]


def synthetic(p):
    s1332, s0954 = p["tv-next-player"], p["tv-legacy-player"]
    e = R.enc(s1332)
    music = "add-transcode-target(type=musicProfile&context=streaming&protocol=http&container=mp3&audioCodec=mp3)"
    out = [
        R.enc(music + "+" + s1332),
        R.enc(music),
        R.enc(s1332 + "+add-transcode-target(type=videoProfile&context=all&protocol=hls&container=mkv"
                      "&videoCodec=h264&audioCodec=eac3,ac3)"),
        R.enc(s1332 + "+add-transcode-target(type=videoProfile&context=streaming&protocol=dash"
                      "&videoCodec=h264&audioCodec=aac,ac3,opus)"),
        R.enc(s1332 + "+add-transcode-target-audio-codec(type=videoProfile&context=streaming&protocol=hls"
                      "&audioCodec=dca,eac3)+append-transcode-target-codec(type=videoProfile&context=all"
                      "&protocol=hls&audioCodec=truehd)+add-transcode-target-codec(type=VIDEOPROFILE"
                      "&audioCodec=FLAC,,opus)"),
        e.replace("%2B", "%2b"),
        e.replace(")", "", 1),
        R.enc(s1332.replace("type=videoProfile&", "", 1)),
        e.replace("audioCodec%3D", "audioCodec=", 1),
        e + "%",
        e + "%2Bfoo%zz",
        R.enc(s1332.replace("audioCodec=aac,pcm,mp3,ac3,eac3", "audioCodec=aac,ac3,xyz,alac,mp2,AAC")),
        R.enc(s1332.replace("audioCodec=aac,pcm,mp3,ac3,eac3", "audioCodec=AAC,AC3,EAC3")),
        R.enc(s1332.replace("audioCodec=aac,pcm,mp3,ac3,eac3", "audioCodec=")),
        R.enc("add-transcode-target(type=videoProfile&videoCodec=h264&audioCodec=aac,ac3)"),
        R.enc(music + "+" + R.block("eac3", "all", "hls")),
        R.enc(s0954 + "+add-transcode-target(type=videoprofile&context=static&protocol=http"
                      "&audioCodec=truehd,dca,pcm)"),
        R.enc("add-transcode-target(type=videoProfile&context=all&protocol=hls&audioCodec=pcm,dca)"),
        R.enc(s1332.replace("context=all&protocol=hls&container", "context=str-eam&protocol=h1s&container")),
        R.enc(s1332 + "+add-transcode-target(type=videoProfile&Context=ALL&protocol=HLS"
                      "&videoCodec=h264&audioCodec=eac3,ac3)"),
        R.enc(s1332.replace("protocol=hls&container", "protocol=hls2&container")),
    ]
    return out


def ordered_subsets(items):
    for k in range(len(items) + 1):
        for combo in itertools.permutations(items, k):
            yield list(combo)


def interleave(rng, on_seq, rest):
    # Keeps the order of on_seq, puts the other codecs at random places.
    slots = [None] * (len(on_seq) + len(rest))
    pos = sorted(rng.sample(range(len(slots)), len(on_seq)))
    for p, c in zip(pos, on_seq):
        slots[p] = c
    it = iter(rest)
    return [c if c is not None else next(it) for c in slots]


def random_order(rng):
    codecs = list(R.KNOWN)
    rng.shuffle(codecs)
    return ",".join(c if rng.random() < 0.6 else "-" + c for c in codecs)


def offered(value):
    d = R.dec(value.split("%2B")[0])
    pr = R.parse(d)
    ac = R.get(pr[1], "audioCodec") if pr else None
    return [c for c in (ac or "").lower().split(",") if c in R.KNOWN] if ac else []


def cases(resources, path, seed):
    rng = random.Random(seed)
    p = load(resources)
    inputs = []
    for name in PROFILES:
        for url in wrappers(R.enc(p[name])):
            inputs.append((url, offered(R.enc(p[name]))))
    for value in synthetic(p):
        for url in wrappers(value)[:2]:
            inputs.append((url, None))

    lines = []
    count = 0
    for idx, (url, app) in enumerate(inputs):
        lines.append("I\t%d\t%s" % (idx, url))

        def case(order, active=True, allow=False, order_b=None, allow_b=False):
            out1 = rewrite(url, cfg(order, enabled=active, allow=allow))
            if order_b is None:
                lines.append("C\t%d\t%d\t%d\t%s\t%s\t-\t0\t-" % (idx, active, allow, order, sha(out1)))
            else:
                out2 = rewrite(out1, cfg(order_b, allow=allow_b))
                lines.append("C\t%d\t%d\t%d\t%s\t%s\t%s\t%d\t%s" % (idx, active, allow, order, sha(out1),
                                                                order_b, allow_b, sha(out2)))

        if app:
            others = [c for c in R.KNOWN if c not in app]
            for seq in ordered_subsets(app):
                rest = ["-" + c for c in app if c not in seq]
                rest += [c if rng.random() < 0.5 else "-" + c for c in others]
                rng.shuffle(rest)
                case(",".join(interleave(rng, seq, rest)))
                count += 1
        for _ in range(400 if app is None else 0):
            case(random_order(rng), allow=rng.random() < 0.3)
            count += 1
        for _ in range(300):
            case(random_order(rng), allow=True)
            count += 1
        for _ in range(300):
            case(random_order(rng), allow=rng.random() < 0.3, order_b=random_order(rng), allow_b=rng.random() < 0.3)
            count += 1
        for _ in range(5):
            case(random_order(rng), active=False)
            count += 1
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    print("inputs %d, cases %d -> %s" % (len(inputs), count, path))


def main():
    if len(sys.argv) >= 3 and sys.argv[1] == "golden":
        golden(sys.argv[2])
    elif len(sys.argv) >= 4 and sys.argv[1] == "cases":
        cases(sys.argv[2], sys.argv[3], int(sys.argv[4]) if len(sys.argv) > 4 else 1)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
