cmake_minimum_required(VERSION 3.24)
project(dcomp_host LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(WIN32)
    # The library's objects but the synthetic underlay's, shared by the DLL and the native test that uses its
    # internals; each compiles the underlay itself (the test with its fault-injection seams).
    add_library(dcomp_host_objects OBJECT
        src/dcomp_graphics.cpp
        src/dcomp_window.cpp
        src/dcomp_planes.cpp
        src/dcomp_skia_device_proxy.cpp
    )

    target_include_directories(dcomp_host_objects
        PUBLIC
            ${CMAKE_CURRENT_SOURCE_DIR}/include
            ${CMAKE_CURRENT_SOURCE_DIR}/src
    )

    target_compile_definitions(dcomp_host_objects
        PUBLIC
            DCOMP_HOST_BUILDING_DLL=1
            UNICODE
            _UNICODE
            WIN32_LEAN_AND_MEAN
            NOMINMAX
            _WIN32_WINNT=0x0A00
    )

    if(MSVC)
        target_compile_options(dcomp_host_objects PUBLIC
            /W4
            /WX
            /permissive-
            /Zc:__cplusplus
            /utf-8
            /EHsc
        )
    endif()

    target_link_libraries(dcomp_host_objects
        PUBLIC
            d3d12
            dxgi
            dcomp
            dwmapi
            dxguid
            user32
            gdi32
            shell32
            ole32
            advapi32
            imm32
    )

    add_library(dcomp_host SHARED src/dcomp_synth_underlay.cpp)
    target_link_libraries(dcomp_host PRIVATE dcomp_host_objects)

    set_target_properties(dcomp_host PROPERTIES
        PREFIX ""
        OUTPUT_NAME "dcomp_host"
    )

    enable_testing()
    add_executable(win_ime_test tests/win_ime_test.cpp)
    target_include_directories(win_ime_test PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${CMAKE_CURRENT_SOURCE_DIR}/src
    )
    if(MSVC)
        target_compile_options(win_ime_test PRIVATE /W4 /WX /permissive- /Zc:__cplusplus /utf-8 /EHsc)
    endif()
    add_test(NAME win_ime_test COMMAND win_ime_test)

    add_executable(win_synth_underlay_test tests/win_synth_underlay_test.cpp src/dcomp_synth_underlay.cpp)
    target_compile_definitions(win_synth_underlay_test PRIVATE DCOMP_SYNTH_TEST_HOOKS=1)
    target_link_libraries(win_synth_underlay_test PRIVATE dcomp_host_objects)
    # It loads the DLL next to it (the unload check).
    add_dependencies(win_synth_underlay_test dcomp_host)
    add_test(NAME win_synth_underlay_test COMMAND win_synth_underlay_test)
    # 77: no desktop session with DWM (a service's session), where no composition swap chain can be made.
    set_tests_properties(win_synth_underlay_test PROPERTIES SKIP_RETURN_CODE 77)
elseif(UNIX AND NOT APPLE)
    find_package(PkgConfig REQUIRED)
    pkg_check_modules(WAYLAND_DEPS REQUIRED IMPORTED_TARGET
        wayland-client
        wayland-egl
        wayland-cursor
        xkbcommon
        egl
        glesv2
        dbus-1
    )
    pkg_check_modules(WAYLAND_PROTOCOLS REQUIRED wayland-protocols)
    pkg_get_variable(WAYLAND_PROTOCOLS_DIR wayland-protocols pkgdatadir)
    find_program(WAYLAND_SCANNER wayland-scanner REQUIRED)

    set(WL_PROTO_OUT "${CMAKE_CURRENT_BINARY_DIR}/protocols")
    file(MAKE_DIRECTORY "${WL_PROTO_OUT}")

    set(WL_PROTOCOL_SOURCES "")
    function(add_wayland_protocol proto_rel_path out_stem)
        set(xml_file "${WAYLAND_PROTOCOLS_DIR}/${proto_rel_path}")
        if(NOT EXISTS "${xml_file}")
            message(FATAL_ERROR "Wayland protocol XML not found: ${xml_file}")
        endif()
        set(hdr_file "${WL_PROTO_OUT}/${out_stem}-client-protocol.h")
        set(src_file "${WL_PROTO_OUT}/${out_stem}-protocol.c")
        add_custom_command(
            OUTPUT "${hdr_file}"
            COMMAND "${WAYLAND_SCANNER}" client-header "${xml_file}" "${hdr_file}"
            DEPENDS "${xml_file}"
            COMMENT "Generating Wayland client header ${out_stem}"
        )
        add_custom_command(
            OUTPUT "${src_file}"
            COMMAND "${WAYLAND_SCANNER}" private-code "${xml_file}" "${src_file}"
            DEPENDS "${xml_file}" "${hdr_file}"
            COMMENT "Generating Wayland protocol code ${out_stem}"
        )
        set(WL_PROTOCOL_SOURCES ${WL_PROTOCOL_SOURCES} "${src_file}" "${hdr_file}" PARENT_SCOPE)
    endfunction()

    add_wayland_protocol("stable/xdg-shell/xdg-shell.xml" "xdg-shell")
    add_wayland_protocol("stable/viewporter/viewporter.xml" "viewporter")
    add_wayland_protocol("staging/fractional-scale/fractional-scale-v1.xml" "fractional-scale-v1")
    add_wayland_protocol("unstable/tablet/tablet-unstable-v2.xml" "tablet-unstable-v2")
    add_wayland_protocol("staging/cursor-shape/cursor-shape-v1.xml" "cursor-shape-v1")
    add_wayland_protocol("unstable/xdg-decoration/xdg-decoration-unstable-v1.xml" "xdg-decoration-unstable-v1")
    add_wayland_protocol("staging/xdg-activation/xdg-activation-v1.xml" "xdg-activation-v1")
    add_wayland_protocol("unstable/text-input/text-input-unstable-v3.xml" "text-input-unstable-v3")

    # Optional xdg-toplevel-icon-v1 (present in wayland-protocols >= 1.37): without it the library builds, but never
    # sets a window icon. scripts/build_native_linux.sh (CI and the harness) requires it.
    option(DCOMP_REQUIRE_XDG_TOPLEVEL_ICON "Fail unless wayland-protocols has xdg-toplevel-icon-v1 (>= 1.37)" OFF)
    set(HAS_XDG_TOPLEVEL_ICON 0)
    if(EXISTS "${WAYLAND_PROTOCOLS_DIR}/staging/xdg-toplevel-icon/xdg-toplevel-icon-v1.xml")
        add_wayland_protocol("staging/xdg-toplevel-icon/xdg-toplevel-icon-v1.xml" "xdg-toplevel-icon-v1")
        set(HAS_XDG_TOPLEVEL_ICON 1)
    elseif(DCOMP_REQUIRE_XDG_TOPLEVEL_ICON)
        message(FATAL_ERROR "wayland-protocols ${WAYLAND_PROTOCOLS_VERSION} at ${WAYLAND_PROTOCOLS_DIR} has no xdg-toplevel-icon-v1: window icons need wayland-protocols >= 1.37")
    endif()

    add_library(wl_protocols STATIC ${WL_PROTOCOL_SOURCES})
    target_include_directories(wl_protocols PUBLIC "${WL_PROTO_OUT}")
    target_link_libraries(wl_protocols PUBLIC PkgConfig::WAYLAND_DEPS)
    set_target_properties(wl_protocols PROPERTIES POSITION_INDEPENDENT_CODE ON)

    add_library(dcomp_host SHARED
        src/wayland/wl_window.cpp
        src/wayland/wl_egl.cpp
        src/wayland/wl_planes.cpp
        src/wayland/wl_portal.cpp
    )

    target_include_directories(dcomp_host
        PUBLIC
            ${CMAKE_CURRENT_SOURCE_DIR}/include
        PRIVATE
            ${CMAKE_CURRENT_SOURCE_DIR}/src/wayland
            ${WL_PROTO_OUT}
    )

    target_compile_definitions(dcomp_host
        PRIVATE
            DCOMP_HOST_BUILDING_DLL=1
            DCOMP_HAS_XDG_TOPLEVEL_ICON=${HAS_XDG_TOPLEVEL_ICON}
    )

    target_compile_options(dcomp_host PRIVATE
        -Wall
        -Wextra
        -Werror
        -Wno-unused-parameter
        -fvisibility=hidden
    )

    target_link_libraries(dcomp_host
        PRIVATE
            wl_protocols
            PkgConfig::WAYLAND_DEPS
            dl
            pthread
    )

    target_link_options(dcomp_host PRIVATE -Wl,--no-undefined)

    set_target_properties(dcomp_host PROPERTIES
        OUTPUT_NAME "dcomp_host"
    )

    enable_testing()
    add_executable(wl_keymap_test tests/wl_keymap_test.cpp)
    add_dependencies(wl_keymap_test wl_protocols)
    target_include_directories(wl_keymap_test PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${CMAKE_CURRENT_SOURCE_DIR}/src/wayland
        ${WL_PROTO_OUT}
    )
    target_compile_options(wl_keymap_test PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(wl_keymap_test PRIVATE PkgConfig::WAYLAND_DEPS)
    add_test(NAME wl_keymap_test COMMAND wl_keymap_test)

    # The harness's stand-in for a version-1 Settings portal (WaylandSuite L3-5); not part of the library.
    add_executable(wl_fake_portal tests/wl_fake_portal.cpp)
    target_compile_options(wl_fake_portal PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(wl_fake_portal PRIVATE PkgConfig::WAYLAND_DEPS)
else()
    message(FATAL_ERROR "Unsupported platform: compose-dcomp native host targets Windows and Linux (Wayland).")
endif()
