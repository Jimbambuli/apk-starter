project('ahl-native', 'c', default_options: ['buildtype=release', 'warning_level=1'])
# Own C code of the runtime: window layer (libwlwin), stand-ins, native bridge shim, test tools.
# JNI headers come from a JDK (option jdk_include); nothing here links against the JVM.

cc = meson.get_compiler('c')
jni = include_directories(get_option('jdk_include'), get_option('jdk_include') / 'linux')
wl = dependency('wayland-client')
xkb = dependency('xkbcommon')
scanner = find_program('wayland-scanner', native: true)
wlp = dependency('wayland-protocols', native: true).get_variable('pkgdatadir')

proto = {}
foreach p : [['xdg-shell', wlp / 'stable/xdg-shell/xdg-shell.xml'],
             ['text-input-unstable-v3', wlp / 'unstable/text-input/text-input-unstable-v3.xml'],
             ['input-method-unstable-v1', wlp / 'unstable/input-method/input-method-unstable-v1.xml'],
             ['xdg-decoration-unstable-v1', wlp / 'unstable/xdg-decoration/xdg-decoration-unstable-v1.xml'],
             ['fractional-scale-v1', wlp / 'staging/fractional-scale/fractional-scale-v1.xml'],
             ['xdg-output-unstable-v1', wlp / 'unstable/xdg-output/xdg-output-unstable-v1.xml'],
             ['viewporter', wlp / 'stable/viewporter/viewporter.xml'],
             ['primary-selection-unstable-v1', wlp / 'unstable/primary-selection/primary-selection-unstable-v1.xml'],
             ['xdg-foreign-unstable-v2', wlp / 'unstable/xdg-foreign/xdg-foreign-unstable-v2.xml'],
             ['xdg-dialog-v1', wlp / 'staging/xdg-dialog/xdg-dialog-v1.xml'],
             ['presentation-time', wlp / 'stable/presentation-time/presentation-time.xml'],
             ['xdg-activation-v1', wlp / 'staging/xdg-activation/xdg-activation-v1.xml'],
             ['linux-dmabuf-v1', wlp / 'stable/linux-dmabuf/linux-dmabuf-v1.xml'],
             ['alpha-modifier-v1', wlp / 'staging/alpha-modifier/alpha-modifier-v1.xml'],
             ['color-representation-v1', wlp / 'staging/color-representation/color-representation-v1.xml'],
             ['cursor-shape-v1', wlp / 'staging/cursor-shape/cursor-shape-v1.xml'],
             ['tablet-v2', wlp / 'stable/tablet/tablet-v2.xml'],   # an object of cursor-shape-v1's requests
             ['pointer-constraints-unstable-v1', wlp / 'unstable/pointer-constraints/pointer-constraints-unstable-v1.xml'],   # pointer capture (W8)
             ['relative-pointer-unstable-v1', wlp / 'unstable/relative-pointer/relative-pointer-unstable-v1.xml'],
             ['xdg-toplevel-icon-v1', wlp / 'staging/xdg-toplevel-icon/xdg-toplevel-icon-v1.xml'],   # window icon (W6)
             ['fake-input', files('fake-input.xml')]]
  proto += {p[0]: [
    custom_target(p[0] + '-h', input: p[1], output: p[0] + '-client-protocol.h', command: [scanner, 'client-header', '@INPUT@', '@OUTPUT@']),
    custom_target(p[0] + '-c', input: p[1], output: p[0] + '-protocol.c', command: [scanner, 'private-code', '@INPUT@', '@OUTPUT@'])]}
endforeach

shared_library('wlwin', 'wlwin.c', 'wlcomp.c', 'vsync.c', proto['linux-dmabuf-v1'], proto['alpha-modifier-v1'], proto['color-representation-v1'], proto['presentation-time'], proto['xdg-shell'], proto['text-input-unstable-v3'], proto['xdg-decoration-unstable-v1'],
  proto['fractional-scale-v1'], proto['xdg-output-unstable-v1'], proto['viewporter'], proto['primary-selection-unstable-v1'], proto['xdg-foreign-unstable-v2'], proto['xdg-dialog-v1'], proto['xdg-activation-v1'], proto['cursor-shape-v1'], proto['tablet-v2'],
  proto['pointer-constraints-unstable-v1'], proto['relative-pointer-unstable-v1'], proto['xdg-toplevel-icon-v1'],
  include_directories: [jni, include_directories('../aosp/vendor/ahl/composer/include')], dependencies: [wl, xkb, dependency('threads'), cc.find_library('m')], install: true)
wlsrv = custom_target('linux-dmabuf-v1-s', input: wlp / 'stable/linux-dmabuf/linux-dmabuf-v1.xml', output: 'linux-dmabuf-v1-server-protocol.h', command: [scanner, 'server-header', '@INPUT@', '@OUTPUT@'])
shared_library('ahl_wlsrv', 'wlsrv.c', wlsrv, proto['linux-dmabuf-v1'][1], include_directories: include_directories('../aosp/vendor/ahl/composer/include'),
  dependencies: [wl, dependency('wayland-server'), dependency('threads')], install: true)
# the audio HAL's streams on the desktop's PipeWire (aosp/vendor/ahl/hal/audio loads it); PipeWire's headers from pkg-config,
# else those of option pw_include (the Flatpak SDK's, as components/broker.sh takes them for the camera) with the
# machine's libpipewire-0.3.so.0; not built without either
pipewire = dependency('libpipewire-0.3', required: false)
if not pipewire.found() and get_option('pw_include') != '' and cc.has_header('pipewire/pipewire.h',
    args: ['-I' + get_option('pw_include') / 'pipewire-0.3', '-I' + get_option('pw_include') / 'spa-0.2'])
  pipewire = declare_dependency(compile_args: ['-I' + get_option('pw_include') / 'pipewire-0.3', '-I' + get_option('pw_include') / 'spa-0.2'],
    link_args: ['-l:libpipewire-0.3.so.0'])
endif
if pipewire.found()
  shared_library('ahl_pipewire', 'pipewire.c', include_directories: include_directories('../aosp/vendor/ahl/hal/audio'),
    gnu_symbol_visibility: 'hidden', dependencies: pipewire, install: true)
endif
shared_library('stats_jni', 'stats_stub.c', include_directories: jni, install: true)
shared_library('mediaparser-jni', 'mediaparser_jni.c', include_directories: jni, install: true)
# ImageReader.<clinit> loads media_jni; on the host its natives live in libandroid_runtime -> empty library
shared_library('media_jni', 'empty.c', install: true)
# NDK libraries of apps without a AHL implementation yet (data/bionic-ahl.cfg maps their names here)
shared_library('ahl_ndk_stub', 'empty.c', install: true)
shared_library('ahl_maxal', 'maxal.c', install: true)   # libOpenMAXAL: no engine
# libvulkan.so of apps: the system loader + Android's WSI (VK_KHR_android_surface on Wayland, vulkan_android.c); needs the
# ANativeWindow headers of the AOSP tree (option aosp)
vulkan = dependency('vulkan')
aosp = get_option('aosp')
if aosp != ''
  aosp_inc = include_directories(aosp / 'frameworks/native/libs/nativewindow/include', aosp / 'frameworks/native/libs/nativebase/include',
    aosp / 'frameworks/native/libs/arect/include', aosp / 'system/core/libcutils/include', aosp / 'system/core/libsystem/include', is_system: true)
  shared_library('ahl_vulkan', 'vulkan_android.c', 'vulkan_ahb.c', include_directories: [aosp_inc, include_directories('../aosp/vendor/ahl/gralloc/include')], dependencies: vulkan,
    c_args: ['-D_Nonnull=', '-D_Nullable=', '-D_Null_unspecified='],   # clang nullability in the NDK headers (gcc here)
    link_args: ['-Wl,--no-as-needed', '-ldl'], install: true)
endif

# test tools: input driver (org_kde_kwin_fake_input) and test input method (KWin --inputmethod)
executable('fakein', 'fakein.c', proto['fake-input'], dependencies: wl, install: true)
executable('testim', 'testim.c', proto['input-method-unstable-v1'], dependencies: wl, install: true)
gio = dependency('gio-unix-2.0', required: false)   # testdnd --ft (FileTransfer portal)
executable('testdnd', 'testdnd.c', proto['xdg-shell'], dependencies: gio.found() ? [wl, gio] : wl,
           c_args: gio.found() ? ['-DWITH_GIO'] : [], install: true)   # W10: a drag source (and target) of the test

# native bridge shim: needs libdl_bio (bionic_translation); only built where that library is given
dlbio = cc.find_library('dl_bio', dirs: get_option('biolib'), required: false)
if dlbio.found()
  shared_library('nbshim', 'nbshim.c', dependencies: dlbio, install: true)
endif

# NDK pieces with real behaviour for bionic code (first user: the WebView provider's libwebviewchromium.so);
# data/bionic-ahl.cfg maps libandroid/libjnigraphics/libmediandk/libaaudio to it
# (it links the host libandroid_runtime, which has the ANativeWindow_* part of libandroid: one name, both libraries)
cbio = cc.find_library('c_bio', dirs: get_option('biolib'), required: false)
art = get_option('android_runtime')
if cbio.found() and art.length() > 0
  # libc of bionic code: what libc_bio and glibc lack, and the calls with a sigset_t
  shared_library('ahl_c', 'bionic_c.c', dependencies: cbio, install: true)
  netc = []
  netinc = []
  if aosp != ''
    netinc = [include_directories(aosp / 'vendor/ahl/net/netd', is_system: true)]
    netc = [aosp / 'frameworks/base/native/android/net.c', aosp / 'vendor/ahl/net/netd_shim.c']   # android/multinetwork.h of AOSP, unchanged
  endif
  shared_library('wvndk', 'wvndk.c', netc, include_directories: [jni, netinc, include_directories(aosp / 'frameworks/native/include', is_system: true)],
    c_args: ['-D__INTRODUCED_IN(x)=', '-DAHL_NETD_OF_PROCESS'], dependencies: [cbio, cc.find_library('resolv'), cc.find_library('dl')], install: true,
    link_args: ['-L' + art[0], '-Wl,--push-state,--no-as-needed', '-landroid_runtime', '-Wl,--pop-state'])
endif
