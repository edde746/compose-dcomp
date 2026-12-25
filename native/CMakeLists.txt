cmake_minimum_required(VERSION 3.24)
project(dcomp_host LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
# Static CRT: the DLL must not depend on whichever msvcp140.dll the launching JDK ships.
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")

if(WIN32)
    set(HOST_SOURCES_WITHOUT_WINDOW
        src/dcomp_graphics.cpp
        src/dcomp_planes.cpp
        src/dcomp_skia_device_proxy.cpp
    )
    add_library(dcomp_host SHARED src/dcomp_window.cpp ${HOST_SOURCES_WITHOUT_WINDOW})
    set_target_properties(dcomp_host PROPERTIES PREFIX "")

    # Includes dcomp_window.cpp with its monitor lookups replaced.
    add_executable(win_fullscreen_monitor_test tests/win_fullscreen_monitor_test.cpp ${HOST_SOURCES_WITHOUT_WINDOW})

    foreach(target dcomp_host win_fullscreen_monitor_test)
        target_include_directories(${target}
            PUBLIC
                ${CMAKE_CURRENT_SOURCE_DIR}/include
            PRIVATE
                ${CMAKE_CURRENT_SOURCE_DIR}/src
        )

        target_compile_definitions(${target}
            PRIVATE
                DCOMP_HOST_BUILDING_DLL=1
                UNICODE
                _UNICODE
                WIN32_LEAN_AND_MEAN
                NOMINMAX
                _WIN32_WINNT=0x0A00
        )

        target_link_libraries(${target}
            PRIVATE
                d3d12
                dxgi
                dcomp
                dwmapi
                dxguid
                user32
                gdi32
                shell32
                shcore
                ole32
                advapi32
                imm32
        )
    endforeach()

    # Synthetic plane content and window capture for the sample and harness; never published.
    add_library(dcomp_testkit SHARED testkit/testkit_win.cpp testkit/synth_underlay_win.cpp)
    set_target_properties(dcomp_testkit PROPERTIES PREFIX "")

    # Compiles the underlay itself, with its fault-injection hooks; loads dcomp_testkit.dll only for the unload check.
    add_executable(win_synth_underlay_test tests/win_synth_underlay_test.cpp testkit/synth_underlay_win.cpp)
    target_compile_definitions(win_synth_underlay_test PRIVATE DCOMP_SYNTH_TEST_HOOKS=1)
    add_dependencies(win_synth_underlay_test dcomp_testkit)

    foreach(target dcomp_testkit win_synth_underlay_test)
        target_include_directories(${target} PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/testkit)
        target_compile_definitions(${target} PRIVATE
            DCOMP_TESTKIT_BUILDING=1 UNICODE _UNICODE WIN32_LEAN_AND_MEAN NOMINMAX _WIN32_WINNT=0x0A00)
        target_link_libraries(${target} PRIVATE d3d12 dxgi dxguid user32 gdi32)
    endforeach()

    enable_testing()
    add_test(NAME win_synth_underlay_test COMMAND win_synth_underlay_test)
    add_test(NAME win_fullscreen_monitor_test COMMAND win_fullscreen_monitor_test)
    # 77: a session without DWM (a service's), where no composition swapchain can be created.
    set_tests_properties(win_synth_underlay_test win_fullscreen_monitor_test PROPERTIES SKIP_RETURN_CODE 77)

    if(MSVC)
        foreach(target dcomp_host dcomp_testkit win_synth_underlay_test win_fullscreen_monitor_test)
            target_compile_options(${target} PRIVATE /W4 /WX /permissive- /Zc:__cplusplus /utf-8 /EHsc)
        endforeach()
    endif()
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

    # Without xdg-toplevel-icon-v1 (wayland-protocols >= 1.37) the library builds but never sets a window icon.
    option(DCOMP_REQUIRE_XDG_TOPLEVEL_ICON "Fail unless wayland-protocols has xdg-toplevel-icon-v1" OFF)
    set(HAS_XDG_TOPLEVEL_ICON 0)
    if(EXISTS "${WAYLAND_PROTOCOLS_DIR}/staging/xdg-toplevel-icon/xdg-toplevel-icon-v1.xml")
        add_wayland_protocol("staging/xdg-toplevel-icon/xdg-toplevel-icon-v1.xml" "xdg-toplevel-icon-v1")
        set(HAS_XDG_TOPLEVEL_ICON 1)
    elseif(DCOMP_REQUIRE_XDG_TOPLEVEL_ICON)
        message(FATAL_ERROR "${WAYLAND_PROTOCOLS_DIR} has no xdg-toplevel-icon-v1: install wayland-protocols >= 1.37")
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
            DCOMP_HAS_XDG_TOPLEVEL_ICON=${HAS_XDG_TOPLEVEL_ICON}
    )

    target_link_libraries(dcomp_host
        PRIVATE
            wl_protocols
            PkgConfig::WAYLAND_DEPS
            dl
            pthread
    )

    # Synthetic plane content for the sample and harness; never published.
    add_library(dcomp_testkit SHARED testkit/testkit_wayland.cpp)
    target_include_directories(dcomp_testkit PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/testkit)
    target_link_libraries(dcomp_testkit PRIVATE wl_protocols PkgConfig::WAYLAND_DEPS)

    foreach(target dcomp_host dcomp_testkit)
        # Listeners name only the events of the protocol version they bind; newer headers may add more.
        target_compile_options(${target} PRIVATE
            -Wall -Wextra -Werror -Wno-unused-parameter -Wno-missing-field-initializers -fvisibility=hidden)
        target_link_options(${target} PRIVATE -Wl,--no-undefined)
    endforeach()

    enable_testing()
    add_executable(wl_keymap_test tests/wl_keymap_test.cpp)
    add_dependencies(wl_keymap_test wl_protocols)
    target_include_directories(wl_keymap_test PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${CMAKE_CURRENT_SOURCE_DIR}/src/wayland
        ${WL_PROTO_OUT}
    )
    target_compile_options(wl_keymap_test PRIVATE -Wall -Wextra -Werror -Wno-missing-field-initializers)
    target_link_libraries(wl_keymap_test PRIVATE PkgConfig::WAYLAND_DEPS)
    add_test(NAME wl_keymap_test COMMAND wl_keymap_test)

    # The harness's stand-in for a version-1 Settings portal
    add_executable(wl_fake_portal tests/wl_fake_portal.cpp)
    target_compile_options(wl_fake_portal PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(wl_fake_portal PRIVATE PkgConfig::WAYLAND_DEPS)
else()
    message(FATAL_ERROR "Unsupported platform: compose-dcomp native host targets Windows and Linux (Wayland).")
endif()
