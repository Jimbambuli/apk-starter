# codecs_xml.py media_codecs_sw.xml: media_codecs.xml of our components (codecs/): AOSP's limits of its software codecs, under our
# names; VA-API's video codecs with the same (no software-codec attribute, no aliases)
import re, sys
s = open(sys.argv[1]).read().replace('c2.android.', 'c2.wegc.')
for name in 'iamf.decoder', 'mpeg2.decoder', 'apv.decoder', 'apv.encoder', 'av1.encoder', 'av1-dav1d.decoder':   # not ours
    s = re.sub(r' *<MediaCodec name="c2\.wegc\.%s".*?</MediaCodec>\n' % re.escape(name), '', s, flags=re.S)

s = re.sub(r'("c2\.wegc\.hevc\.encoder".*?<Limit name="size" min=)"2x2"', r'\1"16x16"', s, flags=re.S)   # libx265's


def hardware(kind):
    out = ''
    for m in re.finditer(r' *<MediaCodec name="c2\.wegc\.(?:%s)".*?</MediaCodec>\n' % kind, s, re.S):
        t = re.sub(r' *<(?:Alias|Attribute name="software-codec").*\n', '', m.group(0)).replace('c2.wegc.', 'c2.wegc.vaapi.')
        t = t.replace('        </MediaCodec>', '            <Limit name="performance-point-1920x1080" range="60-60" />\n        </MediaCodec>')
        if kind.endswith('encoder'):   # what the component does not have; 1080p60
            t = re.sub(r' *<(?:Feature name="(?:intra-refresh|qp-bounds)"|Limit name="(?:quality|complexity)").*\n', '', t).replace('VBR,CBR,CQ', 'VBR,CBR')
            t = re.sub(r'range="1-245760"', 'range="1-489600"', t)
            if 'hevc' in t:
                t = t.replace('max="512x512" />', 'max="2048x2048" />').replace('range="1-4096" /> <!-- max 512x512 -->', 'range="1-32768" /> <!-- max 2048x1024 -->')
                t = t.replace('range="1-259200"', 'range="1-1958400"').replace('range="1-10000000"', 'range="1-40000000"')
        out += re.sub(r' rank="\d+"', '', t)
    return out


s = s.replace('    </Decoders>', hardware(r'(?:avc|hevc|vp8|vp9|av1)\.decoder') + '    </Decoders>').replace('    </Encoders>', hardware(r'(?:avc|hevc)\.encoder') + '    </Encoders>')
sys.stdout.write(s)
