/*
 * Probe HAL2 (not part of the product): plays a 440 Hz tone for a few seconds through the device world's audio HAL
 * (ahl_audio_hal, IModule/default) as audioserver's libaudiohal would (StreamHalAidl.cpp): a port config for the
 * "primary output" mix port and for a device port its routes reach, a patch between them, openOutputStream, then the
 * stream's protocol (StreamDescriptor.aidl): data into the audio FMQ, BURST into the command FMQ, the reply from the reply
 * FMQ. A glibc host program built against the host libraries of the tree (tone.sh); it connects to the broker's shell
 * socket (uid 2000) given as argument.
 * usage: tone SOCKET [SECONDS]
 */
#include <aidl/android/hardware/audio/core/IModule.h>
#include <aidl/android/hardware/audio/core/IStreamOut.h>
#include <android/binder_ibinder_platform.h>
#include <android/binder_libbinder.h>
#include <android/binder_process.h>
#include <android/os/IServiceManager.h>
#include <binder/Parcel.h>
#include <binder/RpcSession.h>
#include <fmq/AidlMessageQueue.h>

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unistd.h>
#include <vector>

using namespace aidl::android::hardware::audio::core;
using namespace aidl::android::media::audio::common;
using aidl::android::hardware::common::fmq::SynchronizedReadWrite;
using android::AidlMessageQueue;

namespace {
using CommandMQ = AidlMessageQueue<StreamDescriptor::Command, SynchronizedReadWrite>;
using ReplyMQ = AidlMessageQueue<StreamDescriptor::Reply, SynchronizedReadWrite>;
using DataMQ = AidlMessageQueue<int8_t, SynchronizedReadWrite>;

int32_t fail(const char* what, const ndk::ScopedAStatus& st) {
    fprintf(stderr, "tone: %s: %s\n", what, st.getDescription().c_str());
    return 1;
}

// setAudioPortConfig as libaudiohal uses it: the first call with the port only returns the module's suggestion, the
// second applies it
bool portConfig(const std::shared_ptr<IModule>& m, int32_t portId, AudioPortConfig* out) {
    AudioPortConfig req, suggested;
    req.portId = portId;
    bool applied = false;
    if (!m->setAudioPortConfig(req, &suggested, &applied).isOk()) return false;
    if (applied) { *out = suggested; return true; }
    req = suggested;
    if (!m->setAudioPortConfig(req, out, &applied).isOk() || !applied) return false;
    return true;
}
}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) { fprintf(stderr, "usage: tone SOCKET [SECONDS]\n"); return 2; }
    const int32_t seconds = argc > 2 ? atoi(argv[2]) : 5;
    using namespace android;
    sp<RpcSession> session = RpcSession::make();
    session->setMaxIncomingThreads(1);
    session->setFileDescriptorTransportMode(RpcSession::FileDescriptorTransportMode::UNIX);
    if (session->setupUnixDomainClient(argv[1]) != OK) { fprintf(stderr, "tone: no broker at %s\n", argv[1]); return 1; }
    Parcel::setDefaultRpcSession(session);
    sp<os::IServiceManager> sm = os::IServiceManager::asInterface(session->getRootObject());
    sp<IBinder> b;
    const char* name = "android.hardware.audio.core.IModule/default";
    for (int32_t i = 0; i < 100 && b == nullptr; i++) {   // servicemanager's waitForService: the first lookup starts the HAL
        if (!sm->checkService(name, &b).isOk()) b = nullptr;
        if (b == nullptr) usleep(100000);
    }
    if (b == nullptr) { fprintf(stderr, "tone: no %s\n", name); return 1; }
    std::shared_ptr<IModule> m = IModule::fromBinder(ndk::SpAIBinder(AIBinder_fromPlatformBinder(b)));
    std::vector<AudioPort> ports;
    if (auto st = m->getAudioPorts(&ports); !st.isOk()) return fail("getAudioPorts", st);
    std::vector<AudioRoute> routes;
    if (auto st = m->getAudioRoutes(&routes); !st.isOk()) return fail("getAudioRoutes", st);
    int32_t mixId = -1, devId = -1;
    for (const AudioPort& p : ports) if (p.name == "primary output" && p.ext.getTag() == AudioPortExt::Tag::mix) mixId = p.id;
    for (const AudioRoute& r : routes)
        for (int32_t s : r.sourcePortIds) if (s == mixId && devId < 0) devId = r.sinkPortId;
    if (mixId < 0 || devId < 0) { fprintf(stderr, "tone: no primary output with a route (mix %d device %d)\n", mixId, devId); return 1; }
    AudioPortConfig mixCfg, devCfg;
    if (!portConfig(m, mixId, &mixCfg) || !portConfig(m, devId, &devCfg)) { fprintf(stderr, "tone: port configs refused\n"); return 1; }
    AudioPatch patch, applied;
    patch.sourcePortConfigIds = {mixCfg.id};
    patch.sinkPortConfigIds = {devCfg.id};
    if (auto st = m->setAudioPatch(patch, &applied); !st.isOk()) return fail("setAudioPatch", st);
    IModule::OpenOutputStreamArguments args;
    args.portConfigId = mixCfg.id;
    aidl::android::hardware::audio::common::PlaybackTrackMetadata track;
    track.usage = AudioUsage::MEDIA;
    track.contentType = AudioContentType::MUSIC;
    track.gain = 1.0f;
    args.sourceMetadata.tracks = {track};
    args.bufferSizeFrames = applied.minimumStreamBufferSizeFrames > 0 ? applied.minimumStreamBufferSizeFrames : 4096;
    IModule::OpenOutputStreamReturn ret;
    if (auto st = m->openOutputStream(args, &ret); !st.isOk()) return fail("openOutputStream", st);
    const StreamDescriptor& d = ret.desc;
    if (d.audio.getTag() != StreamDescriptor::AudioBuffer::Tag::fmq) { fprintf(stderr, "tone: no audio FMQ\n"); return 1; }
    CommandMQ cmd(d.command);
    ReplyMQ reply(d.reply);
    DataMQ data(d.audio.get<StreamDescriptor::AudioBuffer::Tag::fmq>());
    if (!cmd.isValid() || !reply.isValid() || !data.isValid()) { fprintf(stderr, "tone: queues not valid\n"); return 1; }
    const int32_t rate = mixCfg.sampleRate.has_value() ? mixCfg.sampleRate->value : 48000;
    const int32_t frame = d.frameSizeBytes;
    const bool isFloat = mixCfg.format.has_value() && mixCfg.format->pcm == PcmType::FLOAT_32_BIT;
    const int32_t sample = isFloat ? 4 : 2, channels = frame / sample;
    printf("tone: %d Hz, %d channels, %s, frame %d bytes, buffer %lld frames\n", rate, channels, isFloat ? "float" : "int16",
           frame, static_cast<long long>(d.bufferSizeFrames));
    fflush(stdout);
    auto send = [&](const StreamDescriptor::Command& c, StreamDescriptor::Reply* r) {
        return cmd.writeBlocking(&c, 1) && reply.readBlocking(r, 1, 2000000000LL);
    };
    StreamDescriptor::Reply r;
    if (!send(StreamDescriptor::Command::make<StreamDescriptor::Command::Tag::start>(
            std::remove_cvref_t<decltype(StreamDescriptor::Command().get<StreamDescriptor::Command::Tag::start>())>{}), &r) || r.status != 0) {
        fprintf(stderr, "tone: start: status %d\n", r.status); return 1;
    }
    const int32_t burstFrames = rate / 100;   // 10 ms
    std::vector<int8_t> buf(burstFrames * frame);
    int64_t n = 0, xruns = 0;
    for (int32_t i = 0; i < seconds * 100; i++) {
        for (int32_t f = 0; f < burstFrames; f++, n++) {
            const double v = 0.25 * sin(2.0 * M_PI * 440.0 * static_cast<double>(n) / rate);
            for (int32_t c = 0; c < channels; c++) {
                if (isFloat) { const float x = static_cast<float>(v); memcpy(&buf[(f * channels + c) * 4], &x, 4); }
                else { const int16_t x = static_cast<int16_t>(v * 32767); memcpy(&buf[(f * channels + c) * 2], &x, 2); }
            }
        }
        if (!data.write(buf.data(), buf.size())) { fprintf(stderr, "tone: audio FMQ full at burst %d\n", i); return 1; }
        if (!send(StreamDescriptor::Command::make<StreamDescriptor::Command::Tag::burst>(static_cast<int32_t>(buf.size())), &r) ||
            r.status != 0) {
            fprintf(stderr, "tone: burst %d: status %d\n", i, r.status); return 1;
        }
        xruns = r.xrunFrames;
    }
    printf("tone: %lld frames written, %lld xrun frames, last state %d\n", static_cast<long long>(n),
           static_cast<long long>(xruns), static_cast<int32_t>(r.state));
    fflush(stdout);
    std::shared_ptr<IStreamCommon> common;
    if (ret.stream->getStreamCommon(&common).isOk() && common) common->close();
    return 0;
}
