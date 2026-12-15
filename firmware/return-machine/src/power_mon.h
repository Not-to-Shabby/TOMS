/* INA219 power monitor (optional; CONFIG_TOMS_INA219). The measuring tool for the battery-life table:
 * a 0.1 ohm shunt in series on the cell's plus lead, address 0x40, sharing I2C0 with the PN532 (0x24).
 *
 * Nothing in here may block, delay or fail a card read, the BLE link, the watchdog feed or the read log:
 * sampling runs in its own low-priority thread, each INA219 transfer is one complete I2C transaction
 * (the ESP32 I2C driver serialises whole transfers), and a missing or broken part costs one short
 * transfer every ten or sixty seconds and nothing else. See firmware/BATTERY_MONITOR.md. */
#ifndef TOMS_POWER_MON_H
#define TOMS_POWER_MON_H

#include <stdbool.h>
#include <stdint.h>

#include <toms/ina219.h>

#if defined(CONFIG_TOMS_INA219)

/* Starts the sampling thread. Safe to call once, after the I2C bus is up. Returns 0 even when the part
 * is absent (it is looked for again later); a negative errno only if the thread could not be made. */
int power_mon_start(void);

/* A snapshot for the diag reply and the console line. Takes the monitor's own lock briefly. */
void power_mon_snapshot(struct toms_ina_snap *out);

#else

static inline int power_mon_start(void)
{
	return 0;
}

static inline void power_mon_snapshot(struct toms_ina_snap *out)
{
	struct toms_ina_snap none = {.status = TOMS_INA_NOT_FITTED};

	*out = none;
}

#endif /* CONFIG_TOMS_INA219 */

#endif /* TOMS_POWER_MON_H */
