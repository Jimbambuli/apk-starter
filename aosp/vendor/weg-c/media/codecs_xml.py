# codecs_xml.py media_codecs_sw.xml: media_codecs.xml of our components (codecs/): AOSP's limits of its software codecs, under our
# names; VA-API's video codecs with the same (no software-codec attribute, no aliases)
import re, sys
s = open(sys.argv[1]).read().replace('c2.android.', 'c2.wegc.')
for name in 'iamf.decoder', 'mpeg2.decoder', 'apv.decoder', 'apv.encoder', 'av1.encoder', 'av1-dav1d.decoder':   # not ours
    s = re.sub(r' *<MediaCodec name="c2\.wegc\.%s".*?</MediaCodec>\n' % re.escape(name), '', s, flags=re.S)


def hardware(kind):
    out = ''
    for m in re.finditer(r' *<MediaCodec name="c2\.wegc\.(?:avc|hevc|vp8|vp9|av1)\.%s".*?</MediaCodec>\n' % kind, s, re.S):
        if kind == 'encoder' and not re.search('avc|hevc', m.group(0).split('\n')[0]):
            continue
        t = re.sub(r' *<(?:Alias|Attribute name="software-codec").*\n', '', m.group(0)).replace('c2.wegc.', 'c2.wegc.vaapi.')
        out += re.sub(r' rank="\d+"', '', t)
    return out


s = s.replace('    </Decoders>', hardware('decoder') + '    </Decoders>').replace('    </Encoders>', hardware('encoder') + '    </Encoders>')
sys.stdout.write(s)
