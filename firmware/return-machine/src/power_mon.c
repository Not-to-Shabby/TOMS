#include "power_mon.h"

#if defined(CONFIG_TOMS_INA219)

#include <errno.h>

#include <zephyr/device.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/kernel.h>
#include <zephyr/logging/log.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/sys/printk.h>
LOG_MODULE_REGISTER(power_mon, LOG_LEVEL_INF);

/* The INA219 is a child of the same I2C bus as the PN532 (devicetree overlay). */
#define INA_NODE DT_NODELABEL(ina219)
BUILD_ASSERT(DT_NODE_HAS_STATUS(INA_NODE, okay),
	     "CONFIG_TOMS_INA219 needs the ina219 node in app.overlay");
static const struct i2c_dt_spec ina_i2c = I2C_DT_SPEC_GET(INA_NODE);

/* Sampling rate: 1 Hz. UNMEASURED. The chip itself averages 128 samples per channel (about 136 ms per
 * bus+shunt cycle), so a faster rate would only read the same averaged value twice, and one 3-transfer
 * sample per second is a tiny fraction of the bus time at 400 kHz. */
#define SAMPLE_PERIOD_MS 1000u

#define STACK_SIZE 2048
#define PRIO K_LOWEST_APPLICATION_THREAD_PRIO /* below the NFC, display, BLE and trial threads */
static K_THREAD_STACK_DEFINE(stack, STACK_SIZE);
static struct k_thread thread;

/* `state` belongs to the sampling thread alone and is never locked: it is only touched between I2C
 * transfers, so nothing else can wait on it. What the diag command and the console line read is `pub`,
 * a copy made after each step under a lock that is held for a few microseconds, never across the bus. */
static struct toms_ina state;
static struct toms_ina_snap pub = {.status = TOMS_INA_NOT_FITTED};
static K_MUTEX_DEFINE(pub_lock);

/* One register read = one i2c_write_read transaction (pointer write, repeated start, 2-byte read), done
 * under the I2C driver's own per-transfer semaphore. The device sends the high byte first. */
static int rd(void *ctx, uint8_t reg, uint16_t *val)
{
	ARG_UNUSED(ctx);
	uint8_t b[2];
	int rc = i2c_write_read_dt(&ina_i2c, &reg, 1, b, 2);

	if (rc != 0) {
		return rc;
	}
	*val = sys_get_be16(b);
	return 0;
}

static int wr(void *ctx, uint8_t reg, uint16_t val)
{
	ARG_UNUSED(ctx);
	uint8_t b[3] = {reg, (uint8_t)(val >> 8), (uint8_t)val};

	return i2c_write_dt(&ina_i2c, b, sizeof(b));
}

static const struct toms_ina_io io = {NULL, rd, wr};

void power_mon_snapshot(struct toms_ina_snap *out)
{
	k_mutex_lock(&pub_lock, K_FOREVER);
	*out = pub;
	k_mutex_unlock(&pub_lock);
}

static void publish(void)
{
	struct toms_ina_snap sn;

	toms_ina_snapshot(&state, &sn);
	k_mutex_lock(&pub_lock, K_FOREVER);
	pub = sn;
	k_mutex_unlock(&pub_lock);
}

static void loop(void *a, void *b, void *c)
{
	ARG_UNUSED(a);
	ARG_UNUSED(b);
	ARG_UNUSED(c);

	int last = -1;

	for (;;) {
		int rc = 0;

		if (state.status == TOMS_INA_NOT_FITTED) {
			rc = toms_ina_probe(&state, &io, IS_ENABLED(CONFIG_TOMS_INA219_POWER_DOWN));
			if (rc == 0) {
				LOG_INF("INA219 found at 0x%02x", ina_i2c.addr);
			} else if (last != (int)TOMS_INA_NOT_FITTED) {
				LOG_INF("INA219 not fitted (rc %d); looking again every %u s", rc,
					TOMS_INA_REPROBE_MS / 1000u);
			}
		} else if (state.status == TOMS_INA_OK || state.status == TOMS_INA_READ_ERROR) {
			rc = toms_ina_sample(&state, &io, (uint32_t)k_uptime_get());
			if (rc != 0 && rc != -EAGAIN && (int)state.status != last) {
				LOG_WRN("INA219 sample failed (%d)", rc);
			}
		}
		publish();
		if ((int)state.status != last) {
			LOG_INF("INA219 status %d", (int)state.status);
			last = (int)state.status;
		}

		if (IS_ENABLED(CONFIG_TOMS_INA219_CONSOLE) && state.status != TOMS_INA_NOT_FITTED) {
			struct toms_ina_snap sn;
			char line[128];

			power_mon_snapshot(&sn);
			/* One plain line per second for a serial monitor: numbers and fixed words only. It is
			 * built from the snapshot, which has no card UID, bond or key in it. */
			if (toms_ina_format_line(line, sizeof(line), &sn) > 0) {
				printk("%s\n", line);
			}
		}

		uint32_t delay = toms_ina_next_delay_ms(&state);

		k_msleep(delay != 0 ? delay : 10000u); /* power-down on purpose: just look in now and then */
	}
}

int power_mon_start(void)
{
	if (!device_is_ready(ina_i2c.bus)) {
		LOG_ERR("I2C bus not ready: no power monitor");
		return -ENODEV;
	}
	toms_ina_init(&state, SAMPLE_PERIOD_MS);
	k_tid_t t = k_thread_create(&thread, stack, STACK_SIZE, loop, NULL, NULL, NULL, PRIO, 0, K_NO_WAIT);

	if (t == NULL) {
		return -ENOMEM;
	}
	k_thread_name_set(t, "power_mon");
	return 0;
}

#endif /* CONFIG_TOMS_INA219 */
