project('ahl-native', 'c', default_options: ['buildtype=release', 'warning_level=1'])
# Own C code of the runtime outside the AOSP tree: the audio HAL's PipeWire library, the Codec2 HAL's VA-API helper and the test tools.

cc = meson.get_compiler('c')
wl = dependency('wayland-client')
scanner = find_program('wayland-scanner', native: true)
wlp = dependency('wayland-protocols', native: true).get_variable('pkgdatadir')

proto = {}
foreach p : [['xdg-shell', wlp / 'stable/xdg-shell/xdg-shell.xml'],
             ['input-method-unstable-v1', wlp / 'unstable/input-method/input-method-unstable-v1.xml'],
             ['xdg-activation-v1', wlp / 'staging/xdg-activation/xdg-activation-v1.xml'],
             ['fake-input', files('fake-input.xml')]]
  proto += {p[0]: [
    custom_target(p[0] + '-h', input: p[1], output: p[0] + '-client-protocol.h', command: [scanner, 'client-header', '@INPUT@', '@OUTPUT@']),
    custom_target(p[0] + '-c', input: p[1], output: p[0] + '-protocol.c', command: [scanner, 'private-code', '@INPUT@', '@OUTPUT@'])]}
endforeach

# the audio HAL's streams on the desktop's PipeWire (aosp/vendor/ahl/hal/audio loads it); PipeWire's headers from pkg-config,
# else those of option pw_include (the Flatpak SDK's) with the machine's libpipewire-0.3.so.0; not built without either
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

# test tools: input driver (org_kde_kwin_fake_input) and test input method (KWin --inputmethod)
executable('fakein', 'fakein.c', proto['fake-input'], dependencies: wl, install: true)
executable('testim', 'testim.c', proto['input-method-unstable-v1'], dependencies: wl, install: true)
gio = dependency('gio-unix-2.0', required: false)   # testdnd --ft (FileTransfer portal)
executable('testdnd', 'testdnd.c', proto['xdg-shell'], dependencies: gio.found() ? [wl, gio] : wl,
           c_args: gio.found() ? ['-DWITH_GIO'] : [], install: true)   # W10: a drag source (and target) of the test

# W4: a launcher of the desktop that hands out an activation token (xdg-activation-v1), as a menu or dock does
executable('testlaunch', 'testlaunch.c', proto['xdg-shell'], proto['xdg-activation-v1'], dependencies: wl, install: true)

# the VA-API helper of the Codec2 HAL (aosp/vendor/ahl/hal/codec2, protocol ahl_vaapi.h): FFmpeg's decoders on VA-API of the
# machine; not built without them
vaapi_deps = [dependency('libavcodec', required: false), dependency('libavutil', required: false), dependency('libva', required: false),
              dependency('threads')]
if vaapi_deps[0].found() and vaapi_deps[1].found() and vaapi_deps[2].found()
  executable('ahl_vaapi', 'vaapi.c', include_directories: include_directories('../aosp/vendor/ahl/hal/codec2'),
             dependencies: vaapi_deps, install: true)
endif
