/*
 * libwegc_pulse.so: the sound server's socket as an app gets it (libaudioclient's side of AudioFlinger's checks). The
 * PulseAudio protocol has no permissions: whoever has the socket records, loads modules into the server (files, network)
 * and moves other programs' streams. Each app therefore gets a socket of this library in the broker; frames pass
 * unchanged with their descriptors (memfd memory stays shared, only references pass here), control packets are let
 * through by this list:
 *   CREATE_RECORD_STREAM  only with RECORD_AUDIO at that moment (probe.Pulse.mayRecord, as AudioFlinger's recordingAllowed)
 *                         and only from the default source, not a device by name or index, nor another stream's monitor;
 *                         the broker mutes the stream in the server while the app may not record (SET_SOURCE_OUTPUT_MUTE
 *                         put between the app's commands, its answer kept from the app, which cannot unmute)
 *   playback, upload and the app's own streams, server/sink/source information: yes
 *   everything else (modules, cards, other clients' streams, default devices): answered with PA_ERR_ACCESS
 * Two threads per connection (one per direction), one listening thread, all only while an app runs or has sound open.
 * Protocol: 20 byte descriptor (length, channel, offset hi/lo, flags; big endian), payload; channel -1 without flags is a
 * control packet: 'L' command 'L' tag ... (PulseAudio's pstream.c, tagstruct.c, native-common.h)
 */
#define _GNU_SOURCE
#include <jni.h>
#include <arpa/inet.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static JavaVM *jvm;
static jclass cls;
static jmethodID m_may, m_recording;

enum { MAXFD = 8, HEAD = 20, MAXCTL = 1 << 16, CHUNK = 16384 };
enum { CMD_ERROR = 0, CMD_REPLY = 2, CMD_CREATE_RECORD_STREAM = 5, CMD_DELETE_RECORD_STREAM = 6,
       CMD_SET_SOURCE_OUTPUT_MUTE = 99, CMD_ENABLE_SRBCHANNEL = 101, CMD_DISABLE_SRBCHANNEL = 102, ERR_ACCESS = 1, MAXREC = 16, TAG = 0x57000000 /* of our own commands */ };

struct rec { uint32_t tag, channel, index; int state, muted, tries; };   /* state: 0 free, 1 asked for (tag), 2 there */
struct conn {
	int c, s, uid, refs; pthread_mutex_t refl, down, up;   /* down, up: a frame to the client, to the server at a time */
	struct rec rec[MAXREC];   /* with conns_l */
	struct conn *next;
};
static struct conn *conns;
static pthread_mutex_t conns_l = PTHREAD_MUTEX_INITIALIZER;
struct dir { struct conn *k; int from, to, up, nfd, fds[MAXFD]; };
struct listener { int lfd, ev, uid; char path[108], up[108]; };

static int may_record(int uid)
{
	JNIEnv *e;
	if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) != JNI_OK)
		return 0;
	jboolean r = (*e)->CallStaticBooleanMethod(e, cls, m_may, uid);
	if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionClear(e); return 0; }
	return r;
}

static int write_all(int fd, const uint8_t *p, size_t n, int *fds, int nfd)
{
	while (n) {
		struct iovec o = {(void *)p, n};
		struct msghdr m = {.msg_iov = &o, .msg_iovlen = 1};
		char cm[CMSG_SPACE(MAXFD * sizeof(int))];
		if (nfd) {
			m.msg_control = cm; m.msg_controllen = CMSG_SPACE(nfd * sizeof(int));
			struct cmsghdr *c = CMSG_FIRSTHDR(&m);
			c->cmsg_level = SOL_SOCKET; c->cmsg_type = SCM_RIGHTS; c->cmsg_len = CMSG_LEN(nfd * sizeof(int));
			memcpy(CMSG_DATA(c), fds, nfd * sizeof(int));
		}
		ssize_t w = sendmsg(fd, &m, MSG_NOSIGNAL);
		if (w < 0 && errno == EINTR)
			continue;
		if (w <= 0)
			return -1;
		nfd = 0;
		p += w; n -= (size_t)w;
	}
	return 0;
}
/* reads exactly n bytes; descriptors that come along are kept for the frame */
static int read_all(struct dir *d, uint8_t *p, size_t n)
{
	while (n) {
		struct iovec iov = {p, n};
		char cm[CMSG_SPACE(MAXFD * sizeof(int))];
		struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cm, .msg_controllen = sizeof cm};
		ssize_t r = recvmsg(d->from, &m, MSG_CMSG_CLOEXEC);
		if (r < 0 && errno == EINTR)
			continue;
		for (struct cmsghdr *c = r > 0 ? CMSG_FIRSTHDR(&m) : NULL; c; c = CMSG_NXTHDR(&m, c))
			if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
				for (size_t i = 0; i < (c->cmsg_len - CMSG_LEN(0)) / sizeof(int); i++) {
					int fd;
					memcpy(&fd, CMSG_DATA(c) + i * sizeof fd, sizeof fd);
					if (d->nfd < MAXFD) d->fds[d->nfd++] = fd; else close(fd);
				}
		if (r <= 0)
			return -1;
		p += r; n -= (size_t)r;
	}
	return 0;
}
static void drop_fds(struct dir *d) { while (d->nfd) close(d->fds[--d->nfd]); }

/* ---- tagstruct */
struct ts { const uint8_t *p, *end; };
static uint32_t be32(const uint8_t *p) { uint32_t v; memcpy(&v, p, 4); return ntohl(v); }
static int skip(struct ts *t, int depth)   /* one element; the type, or -1 */
{
	if (t->p >= t->end || depth > 4)
		return -1;
	int ty = *t->p++;
	size_t n;
	switch (ty) {
	case 't': { const uint8_t *z = memchr(t->p, 0, t->end - t->p); if (!z) return -1; n = z + 1 - t->p; break; }
	case 'N': case '1': case '0': n = 0; break;
	case 'L': case 'V': n = 4; break;
	case 'B': n = 1; break;
	case 'R': case 'r': case 'T': case 'U': n = 8; break;
	case 'a': n = 6; break;
	case 'm': if (t->p >= t->end) return -1; n = 1 + *t->p; break;
	case 'v': if (t->p >= t->end) return -1; n = 1 + 4 * *t->p; break;
	case 'x': if (t->end - t->p < 4) return -1; n = 4 + be32(t->p); break;
	case 'P':   /* key, length, value ... 'N' */
		for (;;) {
			int k = skip(t, depth + 1);
			if (k == 'N') return ty;
			if (k != 't' || skip(t, depth + 1) != 'L' || skip(t, depth + 1) != 'x') return -1;
		}
	case 'f': return skip(t, depth + 1) == 'B' && skip(t, depth + 1) == 'P' ? ty : -1;
	default: return -1;
	}
	if ((size_t)(t->end - t->p) < n)
		return -1;
	t->p += n;
	return ty;
}
static int get_u32(struct ts *t, uint32_t *v)
{
	if (t->end - t->p < 5 || *t->p != 'L')
		return -1;
	*v = be32(t->p + 1);
	t->p += 5;
	return 0;
}
/* CREATE_RECORD_STREAM after its tag: sample spec, channel map, source index and name, ..., proplist, direct_on_input */
static int default_source(struct ts t)
{
	uint32_t index, direct;
	const uint8_t *name;
	if (skip(&t, 0) != 'a' || skip(&t, 0) != 'm' || get_u32(&t, &index) || index != UINT32_MAX)
		return 0;
	name = t.p;
	int ty = skip(&t, 0);
	if (ty != 'N' && !(ty == 't' && (!strcmp((const char *)name + 1, "@DEFAULT_SOURCE@") || !name[1])))
		return 0;
	while (t.p < t.end) {
		ty = skip(&t, 0);
		if (ty < 0)
			return 0;
		if (ty == 'P')
			return !get_u32(&t, &direct) && direct == UINT32_MAX;
	}
	return 1;   /* a client older than protocol 13: no proplist, no direct_on_input */
}

/* 1 pass, 0 refuse with ERR_ACCESS, -1 drop without an answer, -2 end of the connection */
static int allowed(int uid, const uint8_t *p, size_t n, uint32_t *tag)
{
	struct ts t = {p, p + n};
	uint32_t cmd;
	if (get_u32(&t, &cmd) || get_u32(&t, tag))
		return -2;
	switch (cmd) {
	case 3: case 4: case 6: case 8: case 9: case 10: case 11: case 12: case 13: case 14:   /* playback streams, delete, auth, name, lookup, drain, stat, latency */
	case 15: case 16: case 17: case 18: case 19:                                          /* samples */
	case 20: case 21: case 22: case 23: case 24: case 29: case 33: case 35:               /* server, sinks, sources, sink input, sample info; subscribe */
	case 37: case 41: case 42: case 43: case 46: case 47: case 57: case 58: case 59: case 60: case 69:
	case 72: case 73: case 74: case 75: case 80: case 81: case 82: case 83: case 84: case 85: case 103:   /* own streams; memfd */
	case 88: case 89:                                                                     /* card information */
		return 1;
	case CMD_CREATE_RECORD_STREAM: {
		int src = default_source(t), may = src && may_record(uid);
		if (!may)
			fprintf(stderr, "pulse: uid %d may not record (%s)\n", uid, src ? "RECORD_AUDIO" : "not the default source");
		return may;
	}
	case CMD_ENABLE_SRBCHANNEL: case CMD_DISABLE_SRBCHANNEL:   /* a ring buffer past this proxy */
		return -1;
	default:
		fprintf(stderr, "pulse: uid %d command %u refused\n", uid, cmd);
		return 0;
	}
}

static int refuse(struct conn *k, uint32_t tag)
{
	uint8_t f[HEAD + 15];
	uint32_t h[5] = {htonl(15), UINT32_MAX, 0, 0, 0}, v[3] = {htonl(CMD_ERROR), htonl(tag), htonl(ERR_ACCESS)};
	memcpy(f, h, HEAD);
	for (int i = 0; i < 3; i++) { f[HEAD + 5 * i] = 'L'; memcpy(f + HEAD + 5 * i + 1, &v[i], 4); }
	pthread_mutex_lock(&k->down);
	int r = write_all(k->c, f, sizeof f, NULL, 0);
	pthread_mutex_unlock(&k->down);
	return r;
}

/* ---- record streams */
/* a control packet of the app: a record stream asked for or deleted; -1: one that could not be muted */
static int rec_up(struct conn *k, struct ts t)
{
	uint32_t cmd, tag, ch;
	if (get_u32(&t, &cmd) || get_u32(&t, &tag) || (cmd != CMD_CREATE_RECORD_STREAM && cmd != CMD_DELETE_RECORD_STREAM))
		return 0;
	int del = cmd == CMD_DELETE_RECORD_STREAM, found = 0;
	if ((del && get_u32(&t, &ch)) || (tag & 0xff000000) == TAG)
		return -1;
	pthread_mutex_lock(&conns_l);
	for (int i = 0; i < MAXREC; i++) {
		struct rec *r = &k->rec[i];
		if (del ? r->state == 2 && r->channel == ch : r->state == 0) {
			*r = (struct rec){.tag = tag, .state = !del};
			found = 1;
			break;
		}
	}
	pthread_mutex_unlock(&conns_l);
	return del || found ? 0 : -1;
}
/* a control packet of the server; 1: the answer to a command of ours */
static int rec_down(struct conn *k, struct ts t)
{
	uint32_t cmd, tag, ch, index;
	int made = 0;
	if (get_u32(&t, &cmd) || get_u32(&t, &tag) || (cmd != CMD_REPLY && cmd != CMD_ERROR))
		return 0;
	if ((tag & 0xff000000) == TAG)
		return 1;
	pthread_mutex_lock(&conns_l);
	for (int i = 0; i < MAXREC; i++) {
		struct rec *r = &k->rec[i];
		if (r->state != 1 || r->tag != tag)
			continue;
		if (cmd == CMD_REPLY && !get_u32(&t, &ch) && !get_u32(&t, &index)) {
			r->channel = ch; r->index = index; r->state = made = 2;
		} else
			r->state = 0;
		break;
	}
	pthread_mutex_unlock(&conns_l);
	JNIEnv *e;
	if (made && (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) == JNI_OK) {
		(*e)->CallStaticVoidMethod(e, cls, m_recording);
		if ((*e)->ExceptionCheck(e)) (*e)->ExceptionClear(e);
	}
	return 0;
}
static int live(struct conn *k) { for (int i = 0; i < MAXREC; i++) if (k->rec[i].state == 2) return 1; return 0; }
static jintArray nRecording(JNIEnv *e, jclass c)
{
	(void)c;
	jint u[256]; int n = 0;
	pthread_mutex_lock(&conns_l);
	for (struct conn *k = conns; k && n < 256; k = k->next) if (live(k)) u[n++] = k->uid;
	pthread_mutex_unlock(&conns_l);
	jintArray a = (*e)->NewIntArray(e, n);
	if (a) (*e)->SetIntArrayRegion(e, a, 0, n, u);
	return a;
}
static void nMute(JNIEnv *e, jclass c, jint uid, jboolean on)
{
	(void)e; (void)c;
	pthread_mutex_lock(&conns_l);
	for (struct conn *k = conns; k; k = k->next)
		for (int i = 0; i < MAXREC && k->uid == uid; i++) {
			struct rec *r = &k->rec[i];
			if (r->state != 2 || r->muted == !!on)
				continue;
			uint8_t f[HEAD + 16];
			uint32_t h[5] = {htonl(16), UINT32_MAX, 0, 0, 0}, v[3] = {htonl(CMD_SET_SOURCE_OUTPUT_MUTE), htonl(TAG | (uint32_t)i), htonl(r->index)};
			memcpy(f, h, HEAD);
			for (int j = 0; j < 3; j++) { f[HEAD + 5 * j] = 'L'; memcpy(f + HEAD + 5 * j + 1, &v[j], 4); }
			f[HEAD + 15] = on ? '1' : '0';
			if (pthread_mutex_trylock(&k->up)) {   /* the app is sending; again in a second, but not for ever */
				if (on && ++r->tries > 3)
					shutdown(k->s, SHUT_RDWR);
				continue;
			}
			if (!write_all(k->s, f, sizeof f, NULL, 0)) {
				r->muted = !!on;
				fprintf(stderr, "pulse: uid %d recording %s\n", uid, on ? "silent" : "on");
			}
			pthread_mutex_unlock(&k->up);
		}
	pthread_mutex_unlock(&conns_l);
}

static int frame(struct dir *d, uint8_t *buf)
{
	struct conn *k = d->k;
	if (read_all(d, buf, HEAD))
		return -1;
	uint32_t len = be32(buf), ch = be32(buf + 4), flags = be32(buf + 16);
	int control = ch == UINT32_MAX && flags == 0;
	if (d->up && ch == UINT32_MAX && flags && len)   /* neither a packet nor a shm release/revoke */
		return -1;
	if (control) {
		if (len > MAXCTL || read_all(d, buf + HEAD, len))
			return -1;
		uint32_t tag = 0;
		int a = 1;
		if (d->up)
			a = allowed(k->uid, buf + HEAD, len, &tag);
		else if (len >= 5 && buf[HEAD] == 'L' && be32(buf + HEAD + 1) == CMD_ENABLE_SRBCHANNEL)
			a = -1;
		else if (rec_down(k, (struct ts){buf + HEAD, buf + HEAD + len}))
			a = -1;
		if (a == -2)
			return -1;
		if (a <= 0) { drop_fds(d); return a == 0 ? refuse(k, tag) : 0; }
		if (d->up && rec_up(k, (struct ts){buf + HEAD, buf + HEAD + len}))
			return -1;
	}
	int r;
	pthread_mutex_lock(d->up ? &k->up : &k->down);
	r = write_all(d->to, buf, HEAD + (control ? len : 0), d->fds, d->nfd);
	drop_fds(d);
	for (uint32_t left = control ? 0 : len; left && !r; ) {
		uint32_t n = left < CHUNK ? left : CHUNK;
		r = read_all(d, buf, n) || write_all(d->to, buf, n, d->fds, d->nfd) ? -1 : 0;
		drop_fds(d);
		left -= n;
	}
	pthread_mutex_unlock(d->up ? &k->up : &k->down);
	return r;
}

static void *pump(void *arg)
{
	struct dir *d = arg;
	struct conn *k = d->k;
	uint8_t *buf = malloc(HEAD + MAXCTL);
	while (!frame(d, buf)) ;
	free(buf);
	drop_fds(d);
	shutdown(d->from, SHUT_RDWR);
	shutdown(d->to, SHUT_RDWR);
	free(d);
	pthread_mutex_lock(&k->refl);
	int last = --k->refs == 0;
	pthread_mutex_unlock(&k->refl);
	if (last) {
		pthread_mutex_lock(&conns_l);
		struct conn **q = &conns;
		while (*q != k) q = &(*q)->next;
		*q = k->next;
		pthread_mutex_unlock(&conns_l);
		close(k->c); close(k->s); free(k);
	}
	JNIEnv *e;
	if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) == JNI_OK)
		(*jvm)->DetachCurrentThread(jvm);
	return NULL;
}
static void start_thread(void *(*f)(void *), void *a)
{
	pthread_t t;
	pthread_attr_t at;
	pthread_attr_init(&at);
	pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
	pthread_attr_setstacksize(&at, 256 << 10);
	pthread_create(&t, &at, f, a);
	pthread_attr_destroy(&at);
}

static void *acceptor(void *arg)
{
	struct listener *l = arg;
	for (;;) {
		struct pollfd p[2] = {{l->lfd, POLLIN, 0}, {l->ev, POLLIN, 0}};
		if (poll(p, 2, -1) < 0 && errno == EINTR)
			continue;
		if (p[1].revents)
			break;
		int c = accept4(l->lfd, NULL, NULL, SOCK_CLOEXEC);
		if (c < 0)
			continue;
		int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
		struct sockaddr_un a = {.sun_family = AF_UNIX};
		memcpy(a.sun_path, l->up, sizeof a.sun_path);
		if (s < 0 || connect(s, (struct sockaddr *)&a, sizeof a)) { fprintf(stderr, "pulse: %s: %s\n", l->up, strerror(errno)); close(c); if (s >= 0) close(s); continue; }
		struct conn *k = calloc(1, sizeof *k);
		k->c = c; k->s = s; k->uid = l->uid; k->refs = 2;
		pthread_mutex_init(&k->refl, NULL); pthread_mutex_init(&k->down, NULL); pthread_mutex_init(&k->up, NULL);
		pthread_mutex_lock(&conns_l);
		k->next = conns;
		conns = k;
		pthread_mutex_unlock(&conns_l);
		struct dir *up = calloc(1, sizeof *up), *down = calloc(1, sizeof *down);
		up->k = down->k = k;
		up->from = c; up->to = s; up->up = 1;
		down->from = s; down->to = c;
		start_thread(pump, up);
		start_thread(pump, down);
	}
	close(l->lfd); close(l->ev);   /* the path may be a newer listener's already */
	free(l);
	return NULL;
}

/* Pulse.nStart(listen path, the server's socket, uid): handle, 0 on failure */
static jlong nStart(JNIEnv *e, jclass c, jstring jl, jstring ju, jint uid)
{
	(void)c;
	struct listener *l = calloc(1, sizeof *l);
	const char *p = (*e)->GetStringUTFChars(e, jl, NULL), *u = (*e)->GetStringUTFChars(e, ju, NULL);
	snprintf(l->path, sizeof l->path, "%s", p);
	snprintf(l->up, sizeof l->up, "%s", u);
	(*e)->ReleaseStringUTFChars(e, jl, p);
	(*e)->ReleaseStringUTFChars(e, ju, u);
	l->uid = uid;
	unlink(l->path);
	struct sockaddr_un a = {.sun_family = AF_UNIX};
	memcpy(a.sun_path, l->path, sizeof a.sun_path);
	l->lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	l->ev = eventfd(0, EFD_CLOEXEC);
	if (l->lfd < 0 || l->ev < 0 || bind(l->lfd, (struct sockaddr *)&a, sizeof a) || listen(l->lfd, 8)) {
		fprintf(stderr, "pulse: %s: %s\n", l->path, strerror(errno));
		if (l->lfd >= 0) close(l->lfd);
		if (l->ev >= 0) close(l->ev);
		free(l);
		return 0;
	}
	start_thread(acceptor, l);
	return (jlong)(intptr_t)l;
}
static void nStop(JNIEnv *e, jclass c, jlong h)
{
	(void)e; (void)c;
	struct listener *l = (struct listener *)(intptr_t)h;
	uint64_t one = 1;
	if (l && write(l->ev, &one, sizeof one) < 0)
		perror("pulse: stop");
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *r)
{
	(void)r;
	JNIEnv *e;
	jvm = vm;
	if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK)
		return -1;
	cls = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "probe/Pulse"));
	m_may = (*e)->GetStaticMethodID(e, cls, "mayRecord", "(I)Z");
	m_recording = (*e)->GetStaticMethodID(e, cls, "recording", "()V");
	static const JNINativeMethod m[] = {{"nRecording", "()[I", (void *)nRecording}, {"nMute", "(IZ)V", (void *)nMute}, {"nStart", "(Ljava/lang/String;Ljava/lang/String;I)J", (void *)nStart}, {"nStop", "(J)V", (void *)nStop}};
	return (*e)->RegisterNatives(e, cls, m, 4) ? -1 : JNI_VERSION_1_6;
}
