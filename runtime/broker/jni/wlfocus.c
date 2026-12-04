/*
 * libwegc_wlfocus.so: the broker's own view of which app has the desktop's keyboard focus (InputDispatcher's focused
 * window), without believing the app. Each app process gets its Wayland connection through this proxy in the broker
 * (Zygote.forkNow: WAYLAND_DISPLAY = a socket of this library next to the compositor's). Bytes and file descriptors
 * pass unchanged in both directions (one thread per direction, so a slow side never blocks the other); the proxy only
 * reads along: requests wl_display.get_registry, wl_registry.bind("wl_seat"), wl_seat.get_keyboard name the
 * connection's wl_keyboard objects, the compositor's events wl_keyboard.enter/leave tell whether the connection has the
 * keyboard focus, wl_display.delete_id retires ids (they are reused). Changes go to probe.WlFocus.focus(uid, has).
 * The app cannot fake an enter: events come from the compositor's side of the socket only.
 * The display: as the window layer (native/wlwin.c, W9) the output the app's toplevel that had the keyboard focus last is on
 * (wl_surface.enter of a surface the app made an xdg_toplevel), before that the first wl_output it binds; its current mode
 * and scale at wl_output.done or at a change of output go to probe.WlFocus.output(uid, width, height, scale, fractional
 * scale * 120) (the configuration the broker gives the app); the fractional scale from xdg_output's logical size, for an
 * app that uses wp_fractional_scale_v1, whose preferred_scale events (the scale of its windows) go to probe.WlFocus.preferred.
 * Drops (W10): what a drag of another client offers is read along where the app takes it as text/uri-list or
 * application/vnd.portal.filetransfer (wl_data_offer.receive of the offer of wl_data_device.enter): the proxy hands the
 * compositor a pipe of its own instead of the app's, passes the bytes on and gives them to probe.WlFocus.offered at their
 * end, before the app sees that end. So the broker knows which files the desktop offered, not the app's word for it. Not
 * while a drag of one of the apps is on (wl_data_device.start_drag with a source, until it is cancelled, finished or gone):
 * that offer is the app's own.
 */
#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static JavaVM *jvm;
static jclass cls;
static jmethodID m_focus, m_output, m_preferred, m_offered;
static int own_drags;   /* drags with a source of one of the apps now on (atomic) */
static int trace;   /* WEGC_WLFOCUS_TRACE: every forwarded chunk on stderr */

enum { MAXFD = 28, BUF = 4096, KIND_REGISTRY = 1, KIND_SEAT = 2, KIND_KEYBOARD = 3, KIND_OUTPUT = 4, KIND_XDG_OUTPUTS = 5,
	KIND_XDG_OUTPUT = 6, KIND_SCALES = 7, KIND_SCALE = 8, KIND_WM = 9, KIND_XDG_SURFACE = 10, KIND_TOPLEVEL = 11,
	KIND_DDM = 12, KIND_DEVICE = 13, KIND_SOURCE = 14, KIND_OFFER = 15 };

/* entered: a keyboard's focus, a data source's drag is on, an offer is a drag's from another client (read along);
 * ref: an xdg_output's wl_output, an xdg_surface's wl_surface, a toplevel's surface: the output it entered last;
 * v: a wl_output's current mode width, height, scale, transform by 90 or 270, xdg_output logical width */
typedef struct { uint32_t id; int kind, entered; uint32_t ref; int32_t v[5]; } Obj;
typedef struct Conn {
	int c, s, uid, refs, focused;
	uint32_t output, kbsurf;   /* the display's wl_output (current mode, scale, transform by 90 or 270 below); the toplevel that had the keyboard last */
	int32_t ow, oh, oscale, oturned, olw, fractional, preferred;
	pthread_mutex_t lock;
	Obj *objs; int nobj, cap;
	struct Conn *self;
} Conn;
typedef struct { Conn *k; int from, to, up; uint8_t pend[BUF * 2]; size_t npend; int broken; int reads; char mime[64]; } Dir;
typedef struct { int lfd, ev, uid; char path[4096]; char up[4096]; pthread_t t; } Listener;

static void report(int uid, int has)
{
	JNIEnv *e;
	if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) != JNI_OK)
		return;
	(*e)->CallStaticVoidMethod(e, cls, m_focus, uid, has ? JNI_TRUE : JNI_FALSE);
	if ((*e)->ExceptionCheck(e))
		(*e)->ExceptionClear(e);
}

static void report_output(Conn *k)
{
	JNIEnv *e;
	if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) != JNI_OK)
		return;
	(*e)->CallStaticVoidMethod(e, cls, m_output, k->uid, k->oturned ? k->oh : k->ow, k->oturned ? k->ow : k->oh, k->oscale,
		k->fractional && k->olw > 0 ? ((k->oturned ? k->oh : k->ow) * 120 + k->olw / 2) / k->olw : 0);
	if ((*e)->ExceptionCheck(e))
		(*e)->ExceptionClear(e);
}

static void report_preferred(int32_t scale)
{
	JNIEnv *e;
	if ((*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) != JNI_OK)
		return;
	(*e)->CallStaticVoidMethod(e, cls, m_preferred, scale);
	if ((*e)->ExceptionCheck(e))
		(*e)->ExceptionClear(e);
}

static Obj *obj(Conn *k, uint32_t id)
{
	for (int i = 0; i < k->nobj; i++)
		if (k->objs[i].id == id)
			return &k->objs[i];
	return NULL;
}
static void add(Conn *k, uint32_t id, int kind)
{
	Obj *o = obj(k, id);
	if (!o) {
		if (k->nobj == k->cap) {
			k->cap = k->cap ? k->cap * 2 : 16;
			k->objs = realloc(k->objs, k->cap * sizeof *k->objs);
		}
		o = &k->objs[k->nobj++];
	}
	memset(o, 0, sizeof *o);
	o->id = id; o->kind = kind;
}
/* the display is now the output oid (W9); 2 if that changed it and its values are known */
static int switch_output(Conn *k, uint32_t oid)
{
	Obj *o = oid ? obj(k, oid) : NULL;
	if (!o || o->kind != KIND_OUTPUT || oid == k->output)
		return 0;
	k->output = oid; k->ow = o->v[0]; k->oh = o->v[1]; k->oscale = o->v[2]; k->oturned = o->v[3]; k->olw = o->v[4];
	return k->ow > 0 ? 2 : 0;
}
/* under k->lock; reports outside it */
static int focus_now(Conn *k)
{
	for (int i = 0; i < k->nobj; i++)
		if (k->objs[i].kind == KIND_KEYBOARD && k->objs[i].entered)
			return 1;
	return 0;
}

/* a data source's drag ended (cancelled, finished, destroyed) */
static void drag_over(Obj *s)
{
	if (s && s->kind == KIND_SOURCE && s->entered) {
		s->entered = 0;
		__atomic_sub_fetch(&own_drags, 1, __ATOMIC_SEQ_CST);
	}
}

/* wl_registry.bind(name, interface string, version, new_id): the interface is ifc */
static int binds(const uint32_t *w, uint32_t n, const char *ifc)
{
	uint32_t len = w[3], words = (len + 3) / 4;
	return len == strlen(ifc) + 1 && 4 + words + 2 <= n && !memcmp(&w[4], ifc, len);
}

/* one complete message; returns bits: 1 the connection's focus changed, 2 its display (the done of its output, another output), 4 a window's scale */
static int message(Dir *d, const uint32_t *w, uint32_t size)
{
	Conn *k = d->k;
	uint32_t id = w[0], op = w[1] & 0xffff, n = size / 4;
	Obj *o = obj(k, id);
	if (d->up) {   /* client -> compositor: requests */
		if (id == 1 && op == 1 && n >= 3)
			add(k, w[2], KIND_REGISTRY);   /* wl_display.get_registry(new_id) */
		else if (o && o->kind == KIND_REGISTRY && op == 0 && n >= 4) {
			uint32_t words = (w[3] + 3) / 4;
			if (binds(w, n, "wl_seat"))
				add(k, w[4 + words + 1], KIND_SEAT);
			else if (binds(w, n, "wl_output")) {   /* every output (W9), the first is the display until a toplevel enters one */
				add(k, w[4 + words + 1], KIND_OUTPUT);
				obj(k, w[4 + words + 1])->v[2] = 1;
				if (!k->output)
					k->output = w[4 + words + 1];
			} else if (binds(w, n, "xdg_wm_base"))
				add(k, w[4 + words + 1], KIND_WM);
			else if (binds(w, n, "wl_data_device_manager"))
				add(k, w[4 + words + 1], KIND_DDM);
			else if (binds(w, n, "zxdg_output_manager_v1"))
				add(k, w[4 + words + 1], KIND_XDG_OUTPUTS);
			else if (binds(w, n, "wp_fractional_scale_manager_v1")) {
				add(k, w[4 + words + 1], KIND_SCALES);
				k->fractional = 1;
			}
		} else if (o && o->kind == KIND_SEAT && op == 1 && n >= 3)
			add(k, w[2], KIND_KEYBOARD);   /* wl_seat.get_keyboard(new_id) */
		else if (o && o->kind == KIND_XDG_OUTPUTS && op == 1 && n >= 4) {
			add(k, w[2], KIND_XDG_OUTPUT);   /* zxdg_output_manager_v1.get_xdg_output(new_id, output) */
			obj(k, w[2])->ref = w[3];
		} else if (o && o->kind == KIND_WM && op == 2 && n >= 4) {
			add(k, w[2], KIND_XDG_SURFACE);   /* xdg_wm_base.get_xdg_surface(new_id, surface) */
			obj(k, w[2])->ref = w[3];
		} else if (o && o->kind == KIND_XDG_SURFACE && op == 1 && n >= 3)
			add(k, o->ref, KIND_TOPLEVEL);   /* xdg_surface.get_toplevel: its surface is a toplevel's */
		else if (o && o->kind == KIND_SCALES && op == 1 && n >= 4)
			add(k, w[2], KIND_SCALE);   /* wp_fractional_scale_manager_v1.get_fractional_scale(new_id, surface) */
		else if (o && o->kind == KIND_DDM && op == 0 && n >= 3)
			add(k, w[2], KIND_SOURCE);   /* wl_data_device_manager.create_data_source(new_id) */
		else if (o && o->kind == KIND_DDM && op == 1 && n >= 4)
			add(k, w[2], KIND_DEVICE);   /* wl_data_device_manager.get_data_device(new_id, seat) */
		else if (o && o->kind == KIND_DEVICE && op == 0 && n >= 6 && w[2]) {   /* wl_data_device.start_drag(source, ...) */
			Obj *s = obj(k, w[2]);
			if (s && s->kind == KIND_SOURCE && !s->entered) {
				s->entered = 1;
				__atomic_add_fetch(&own_drags, 1, __ATOMIC_SEQ_CST);
			}
		} else if (o && o->kind == KIND_SOURCE && op == 1)
			drag_over(o);   /* wl_data_source.destroy */
		else if (o && o->kind == KIND_OFFER && op == 1 && o->entered && n >= 3 && w[2] > 1 && w[2] < sizeof d->mime
				&& 3 + (w[2] + 3) / 4 <= n) {   /* wl_data_offer.receive(mime, fd) of a drag's offer */
			const char *m = (const char *)&w[3];
			if (!strncmp(m, "text/uri-list", w[2]) || !strncmp(m, "application/vnd.portal.filetransfer", w[2])) {
				d->reads++;
				memcpy(d->mime, m, w[2]);
				d->mime[w[2] - 1] = 0;
			}
		}
		return 0;
	}
	/* compositor -> client: events */
	int before = k->focused, r = 0;
	if (id == 1 && op == 1 && n >= 3) {   /* wl_display.delete_id(id) */
		Obj *x = obj(k, w[2]);
		drag_over(x);
		if (x)
			*x = k->objs[--k->nobj];
	} else if (o && o->kind == KIND_KEYBOARD && (op == 1 || op == 2)) {
		o->entered = op == 1;   /* wl_keyboard.enter / leave */
		Obj *t = op == 1 && n >= 4 ? obj(k, w[3]) : NULL;   /* enter(serial, surface, keys): a toplevel's? */
		if (t && t->kind == KIND_TOPLEVEL) {
			k->kbsurf = t->id;
			r |= switch_output(k, t->ref);
		}
	} else if (o && o->kind == KIND_OUTPUT) {
		if (op == 0 && n >= 9) o->v[3] = w[n - 1] & 1;                                             /* geometry: transform (last) */
		else if (op == 1 && n >= 6 && (w[2] & 1)) { o->v[0] = (int32_t)w[3]; o->v[1] = (int32_t)w[4]; }   /* mode, current */
		else if (op == 3 && n >= 3) o->v[2] = (int32_t)w[2];                                       /* scale */
		else if (op == 2 && id == k->output) {                                                     /* done */
			k->ow = o->v[0]; k->oh = o->v[1]; k->oscale = o->v[2]; k->oturned = o->v[3];
			return 2;
		}
	}
	else if (o && o->kind == KIND_XDG_OUTPUT && op == 1 && n >= 4) {   /* logical_size */
		Obj *x = obj(k, o->ref);
		if (x)
			x->v[4] = (int32_t)w[2];
		if (o->ref == k->output)
			k->olw = (int32_t)w[2];
	} else if (o && o->kind == KIND_TOPLEVEL && op == 0 && n >= 3) {   /* wl_surface.enter(output) of a toplevel */
		o->ref = w[2];
		if (!k->kbsurf || k->kbsurf == id)
			r |= switch_output(k, w[2]);
	} else if (o && o->kind == KIND_DEVICE && op == 0 && n >= 3)
		add(k, w[2], KIND_OFFER);   /* wl_data_device.data_offer(new_id) */
	else if (o && o->kind == KIND_DEVICE && op == 1 && n >= 7) {   /* enter(serial, surface, x, y, offer): a drag's offer */
		Obj *f = obj(k, w[6]);
		if (f && f->kind == KIND_OFFER)
			f->entered = __atomic_load_n(&own_drags, __ATOMIC_SEQ_CST) == 0;
	} else if (o && o->kind == KIND_SOURCE && (op == 2 || op == 4))
		drag_over(o);   /* wl_data_source.cancelled, dnd_finished */
	else if (o && o->kind == KIND_SCALE && op == 0 && n >= 3) {
		k->preferred = (int32_t)w[2];   /* preferred_scale */
		return 4;
	}
	k->focused = focus_now(k);
	return r | (k->focused != before);
}

static void parse(Dir *d, const uint8_t *b, size_t n)
{
	if (d->broken)
		return;
	if (d->npend + n > sizeof d->pend) { d->broken = 1; fprintf(stderr, "wlfocus: message too long, stop reading along\n"); return; }
	memcpy(d->pend + d->npend, b, n);
	d->npend += n;
	size_t at = 0;
	while (d->npend - at >= 8) {
		uint32_t w[2];
		memcpy(w, d->pend + at, 8);
		uint32_t size = w[1] >> 16;
		if (size < 8 || size % 4) { d->broken = 1; fprintf(stderr, "wlfocus: bad message size %u\n", size); return; }
		if (d->npend - at < size)
			break;
		uint32_t msg[BUF / 2];
		if (size > sizeof msg) { d->broken = 1; return; }
		memcpy(msg, d->pend + at, size);
		pthread_mutex_lock(&d->k->lock);
		int changed = message(d, msg, size), has = d->k->focused;
		pthread_mutex_unlock(&d->k->lock);
		if (changed & 1)
			report(d->k->uid, has);
		if (changed & 2)
			report_output(d->k);
		if (changed & 4)
			report_preferred(d->k->preferred);
		at += size;
	}
	memmove(d->pend, d->pend + at, d->npend - at);
	d->npend -= at;
}

/* the bytes of a drag's offer the app takes (pipe in, from the source) on to the app (out); at their end to the broker */
typedef struct { int in, out, uid; char mime[64]; } Along;
static void *along(void *arg)
{
	Along *a = arg;
	sigset_t s;
	sigemptyset(&s); sigaddset(&s, SIGPIPE);
	pthread_sigmask(SIG_BLOCK, &s, NULL);   /* the app may have stopped reading */
	size_t cap = 65536, n = 0;
	uint8_t *b = malloc(cap), buf[4096];
	int whole = 1;
	for (;;) {
		ssize_t r = read(a->in, buf, sizeof buf);
		if (r < 0 && errno == EINTR)
			continue;
		if (r <= 0)
			break;
		if (n + (size_t)r <= cap) { memcpy(b + n, buf, (size_t)r); n += (size_t)r; } else whole = 0;
		for (ssize_t off = 0; off < r;) {
			ssize_t w = write(a->out, buf + off, (size_t)(r - off));
			if (w < 0 && errno == EINTR)
				continue;
			if (w <= 0)
				break;
			off += w;
		}
	}
	JNIEnv *e;
	if (whole && (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL) == JNI_OK) {
		jstring m = (*e)->NewStringUTF(e, a->mime);
		jbyteArray v = (*e)->NewByteArray(e, (jsize)n);
		if (m && v) {
			(*e)->SetByteArrayRegion(e, v, 0, (jsize)n, (const jbyte *)b);
			(*e)->CallStaticVoidMethod(e, cls, m_offered, a->uid, m, v);
		}
		if ((*e)->ExceptionCheck(e))
			(*e)->ExceptionClear(e);
		(*jvm)->DetachCurrentThread(jvm);
	} else if (!whole)
		fprintf(stderr, "wlfocus: dropped %s longer than %zu bytes, not read along\n", a->mime, cap);
	close(a->in); close(a->out);
	free(b); free(a);
	return NULL;
}

static void unref(Conn *k)
{
	pthread_mutex_lock(&k->lock);
	int last = --k->refs == 0, had = k->focused;
	pthread_mutex_unlock(&k->lock);
	if (!last)
		return;
	if (had)
		report(k->uid, 0);
	close(k->c); close(k->s);
	free(k->objs);
	free(k);
}

static void *pump(void *arg)
{
	Dir *d = arg;
	uint8_t buf[BUF];
	char cm[CMSG_SPACE(MAXFD * sizeof(int))];
	for (;;) {
		struct iovec iov = {buf, sizeof buf};
		struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cm, .msg_controllen = sizeof cm};
		ssize_t r = recvmsg(d->from, &m, MSG_CMSG_CLOEXEC);
		if (r < 0 && errno == EINTR)
			continue;
		if (r <= 0)
			break;
		int fds[MAXFD], nfd = 0;
		for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
			if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
				int k = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
				for (int i = 0; i < k && nfd < MAXFD; i++)
					memcpy(&fds[nfd++], CMSG_DATA(c) + i * sizeof(int), sizeof(int));
			}
		if (trace)
			fprintf(stderr, "wlfocus: %s %zd bytes %d fds\n", d->up ? "up" : "down", r, nfd);
		d->reads = 0;
		parse(d, buf, (size_t)r);
		if (d->reads == 1 && nfd == 1) {   /* the drag's receive is the only request with a descriptor: read along */
			int p[2];
			Along *a = malloc(sizeof *a);
			if (a && !pipe2(p, O_CLOEXEC)) {
				a->in = p[0]; a->out = fds[0]; a->uid = d->k->uid;
				memcpy(a->mime, d->mime, sizeof a->mime);
				fds[0] = p[1];
				pthread_t t;
				pthread_attr_t at;
				pthread_attr_init(&at);
				pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
				pthread_create(&t, &at, along, a);
				pthread_attr_destroy(&at);
			} else
				free(a);
		} else if (d->reads)
			fprintf(stderr, "wlfocus: a drop's %s among %d descriptors, not read along\n", d->mime, nfd);
		size_t off = 0;
		int ok = 1;
		while (off < (size_t)r) {
			struct iovec o = {buf + off, (size_t)r - off};
			struct msghdr s = {.msg_iov = &o, .msg_iovlen = 1};
			char sc[CMSG_SPACE(MAXFD * sizeof(int))];
			if (nfd) {   /* the descriptors go with the first bytes, as they came */
				s.msg_control = sc; s.msg_controllen = CMSG_SPACE(nfd * sizeof(int));
				struct cmsghdr *c = CMSG_FIRSTHDR(&s);
				c->cmsg_level = SOL_SOCKET; c->cmsg_type = SCM_RIGHTS; c->cmsg_len = CMSG_LEN(nfd * sizeof(int));
				memcpy(CMSG_DATA(c), fds, nfd * sizeof(int));
			}
			ssize_t w = sendmsg(d->to, &s, MSG_NOSIGNAL);
			if (w < 0 && errno == EINTR)
				continue;
			if (w <= 0) { ok = 0; break; }
			for (int i = 0; i < nfd; i++)
				close(fds[i]);
			nfd = 0;
			off += (size_t)w;
		}
		for (int i = 0; i < nfd; i++)
			close(fds[i]);
		if (!ok)
			break;
	}
	shutdown(d->from, SHUT_RDWR);
	shutdown(d->to, SHUT_RDWR);
	Conn *k = d->k;
	free(d);
	unref(k);
	JNIEnv *e;
	if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) == JNI_OK)
		(*jvm)->DetachCurrentThread(jvm);
	return NULL;
}

/* The address of a socket path of any length: sun_path holds 108 bytes, a longer path (a Flatpak's data folder in a long home)
 * goes through its directory, /proc/self/fd/N/NAME (*dir = N, to be closed after bind/connect; -1: not needed). */
static int unix_addr(const char *path, struct sockaddr_un *a, int *dir)
{
	*dir = -1;
	memset(a, 0, sizeof *a);
	a->sun_family = AF_UNIX;
	if (strlen(path) < sizeof a->sun_path) { strcpy(a->sun_path, path); return 0; }
	const char *slash = strrchr(path, '/');
	if (!slash) { errno = ENAMETOOLONG; return -1; }
	char d[4096];
	snprintf(d, sizeof d, "%.*s", (int)(slash - path), path);
	*dir = open(d[0] ? d : "/", O_PATH | O_DIRECTORY | O_CLOEXEC);
	if (*dir < 0) return -1;
	if ((size_t)snprintf(a->sun_path, sizeof a->sun_path, "/proc/self/fd/%d/%s", *dir, slash + 1) >= sizeof a->sun_path) {
		close(*dir); *dir = -1; errno = ENAMETOOLONG; return -1;
	}
	return 0;
}

static int unix_connect(const char *path)
{
	int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0), dir;
	struct sockaddr_un a;
	if (fd >= 0 && unix_addr(path, &a, &dir) == 0) {
		int r = connect(fd, (struct sockaddr *)&a, sizeof a);
		if (dir >= 0) close(dir);
		if (r == 0) return fd;
	}
	if (fd >= 0)
		close(fd);
	return -1;
}

static void *acceptor(void *arg)
{
	Listener *l = arg;
	for (;;) {
		struct pollfd p[2] = {{l->lfd, POLLIN, 0}, {l->ev, POLLIN, 0}};
		if (poll(p, 2, -1) < 0 && errno == EINTR)
			continue;
		if (p[1].revents)
			break;
		if (!(p[0].revents & POLLIN))
			continue;
		int c = accept4(l->lfd, NULL, NULL, SOCK_CLOEXEC);
		if (c < 0)
			continue;
		int s = unix_connect(l->up);
		if (trace)
			fprintf(stderr, "wlfocus: uid %d connection, compositor %s fd %d\n", l->uid, l->up, s);
		if (s < 0) { fprintf(stderr, "wlfocus: compositor %s: %s\n", l->up, strerror(errno)); close(c); continue; }
		Conn *k = calloc(1, sizeof *k);
		k->c = c; k->s = s; k->uid = l->uid; k->refs = 2;
		pthread_mutex_init(&k->lock, NULL);
		Dir *up = calloc(1, sizeof *up), *down = calloc(1, sizeof *down);
		up->k = down->k = k;
		up->from = c; up->to = s; up->up = 1;
		down->from = s; down->to = c;
		pthread_t t;
		pthread_attr_t at;
		pthread_attr_init(&at);
		pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
		pthread_create(&t, &at, pump, up);
		pthread_create(&t, &at, pump, down);
		pthread_attr_destroy(&at);
	}
	close(l->lfd); close(l->ev);
	unlink(l->path);
	free(l);
	return NULL;
}

/* WlFocus.nStart(listen path, compositor path, uid): handle, 0 on failure */
static jlong nStart(JNIEnv *e, jclass c, jstring jl, jstring ju, jint uid)
{
	(void)c;
	Listener *l = calloc(1, sizeof *l);
	const char *p = (*e)->GetStringUTFChars(e, jl, NULL), *u = (*e)->GetStringUTFChars(e, ju, NULL);
	snprintf(l->path, sizeof l->path, "%s", p);
	snprintf(l->up, sizeof l->up, "%s", u);
	(*e)->ReleaseStringUTFChars(e, jl, p);
	(*e)->ReleaseStringUTFChars(e, ju, u);
	l->uid = uid;
	unlink(l->path);
	struct sockaddr_un a;
	int dir = -1;
	l->lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	l->ev = eventfd(0, EFD_CLOEXEC);
	int bad = l->lfd < 0 || l->ev < 0 || unix_addr(l->path, &a, &dir) || bind(l->lfd, (struct sockaddr *)&a, sizeof a) || listen(l->lfd, 8);
	if (dir >= 0) { int e = errno; close(dir); errno = e; }
	if (bad) {
		fprintf(stderr, "wlfocus: %s: %s\n", l->path, strerror(errno));
		if (l->lfd >= 0) close(l->lfd);
		if (l->ev >= 0) close(l->ev);
		free(l);
		return 0;
	}
	pthread_create(&l->t, NULL, acceptor, l);
	pthread_detach(l->t);
	return (jlong)(intptr_t)l;
}
/* no new connections; open ones end with the app's process (its side of the socket closes) */
static void nStop(JNIEnv *e, jclass c, jlong h)
{
	(void)e; (void)c;
	Listener *l = (Listener *)(intptr_t)h;
	uint64_t one = 1;
	if (l && write(l->ev, &one, sizeof one) < 0)
		perror("wlfocus: stop");
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r)
{
	(void)r;
	jvm = vm;
	trace = getenv("WEGC_WLFOCUS_TRACE") != NULL;
	JNIEnv *e;
	if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK)
		return -1;
	cls = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "probe/WlFocus"));
	m_focus = (*e)->GetStaticMethodID(e, cls, "focus", "(IZ)V");
	m_output = (*e)->GetStaticMethodID(e, cls, "output", "(IIIII)V");
	m_preferred = (*e)->GetStaticMethodID(e, cls, "preferred", "(I)V");
	m_offered = (*e)->GetStaticMethodID(e, cls, "offered", "(ILjava/lang/String;[B)V");
	JNINativeMethod nm[] = {
		{"nStart", "(Ljava/lang/String;Ljava/lang/String;I)J", (void *)nStart},
		{"nStop", "(J)V", (void *)nStop},
	};
	(*e)->RegisterNatives(e, cls, nm, 2);
	return JNI_VERSION_1_6;
}
