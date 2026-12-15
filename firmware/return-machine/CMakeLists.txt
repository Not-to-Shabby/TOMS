cmake_minimum_required(VERSION 3.20.0)
find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(return_machine LANGUAGES C)

# Portable core shared with the host-side unit tests (firmware/lib/toms_core).
set(TOMS_CORE ${CMAKE_CURRENT_LIST_DIR}/../lib/toms_core)

target_sources(app PRIVATE
  src/main.c
  src/reset_reason.c
  src/pn532.c
  src/buzzer.c
  src/button.c
  src/display_test.c
  src/trial.c
  src/readstore.c
  src/battery.c
  src/ble/svc.c
  src/ble/ota.c
  src/ota_ui.c
  ${TOMS_CORE}/src/crc16.c
  ${TOMS_CORE}/src/codec.c
  ${TOMS_CORE}/src/state_table.c
  ${TOMS_CORE}/src/ring.c
  ${TOMS_CORE}/src/clock.c
  ${TOMS_CORE}/src/guard.c
  ${TOMS_CORE}/src/reset.c
  ${TOMS_CORE}/src/ota.c
  ${TOMS_CORE}/src/sha256.c
  ${TOMS_CORE}/src/sig.c
  ${TOMS_CORE}/src/readlog.c
  ${TOMS_CORE}/src/late.c
  ${TOMS_CORE}/src/pairing.c
  ${TOMS_CORE}/src/bondclr.c
  ${TOMS_CORE}/src/authz.c
  ${TOMS_CORE}/src/keyring.c
  ${TOMS_CORE}/src/wire.c
)

if(CONFIG_TOMS_INA219)
  target_sources(app PRIVATE
    src/power_mon.c
    ${TOMS_CORE}/src/ina219.c
  )
endif()

target_include_directories(app PRIVATE
  src
  ${TOMS_CORE}/include
)
