/* INA219 current monitor (optional bench and field measuring tool). Pure code: the firmware supplies
 * register access, a bus lock and the clock, so everything here runs on the host against a fake device.
 *
 * Wiring (firmware/BATTERY_MONITOR.md): the INA219 sits in series on the cell's plus lead, IN+ on the cell,
 * IN- on the charge module; shunt 0.1 ohm; address 0x40; Vcc is the 3.3 V rail. Current INTO the cell
 * (charging) reads NEGATIVE; that sign is UNVERIFIED until the bench check. The bus voltage is measured at
 * IN- (the module side), so it is the cell voltage minus the drop across the shunt.
 *
 * Source for every register fact: TI INA219 datasheet SBOS448G (Dec 2015), sections 8.5 and 8.6. */
#ifndef TOMS_INA219_H
#define TOMS_INA219_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* ---- registers (datasheet 8.6, Table 2) ------------------------------------------------------- */
#define TOMS_INA_REG_CONFIG 0x00u
#define TOMS_INA_REG_SHUNT 0x01u
#define TOMS_INA_REG_BUS 0x02u
#define TOMS_INA_REG_POWER 0x03u /* never read: reading it clears CNVR (datasheet 8.6.3.2) */
#define TOMS_INA_REG_CURRENT 0x04u
#define TOMS_INA_REG_CAL 0x05u

#define TOMS_INA_CONFIG_RST 0x8000u
#define TOMS_INA_CONFIG_RESET_VALUE 0x399Fu /* datasheet 8.6.2.1: the value after any reset */
#define TOMS_INA_BUS_CNVR 0x0002u           /* bus register bit 1: conversion ready */
#define TOMS_INA_BUS_OVF 0x0001u            /* bus register bit 0: math overflow */

/* ---- the configuration this firmware writes ----------------------------------------------------
 * BRNG = 0 (16 V range): the cell is at most 4.2 V and the 32 V range only costs nothing but headroom we
 *          do not use; both ranges have the same 4 mV LSB.
 * PGA  = /8 (+-320 mV): across 0.1 ohm that is +-3.2 A, enough for a 2000 mAh cell feeding a boost module
 *          (a 5 V / 1 A load is about 1.5 A from the cell) and a 1 A charger; the 3.2 A end is the usual
 *          default. A smaller range would saturate on a start-up surge.
 * BADC = SADC = 1111 (128-sample average, 68.1 ms each, a bus+shunt cycle of ~136 ms): a boost converter
 *          draws pulsed current, so the longest averaging gives the steadiest number at our slow sample
 *          rate. It only adds latency (the register is up to ~136 ms old).
 * MODE = 111 (shunt and bus, continuous). */
#define TOMS_INA_BRNG 0u
#define TOMS_INA_PGA 3u
#define TOMS_INA_ADC_128 0xFu
#define TOMS_INA_MODE_CONTINUOUS 7u
#define TOMS_INA_MODE_POWER_DOWN 0u
#define TOMS_INA_CONFIG                                                                           \
	((uint16_t)((TOMS_INA_BRNG << 13) | (TOMS_INA_PGA << 11) | (TOMS_INA_ADC_128 << 7) |     \
		    (TOMS_INA_ADC_128 << 3) | TOMS_INA_MODE_CONTINUOUS))
#define TOMS_INA_CONFIG_POWER_DOWN ((uint16_t)(TOMS_INA_CONFIG & ~7u))

/* Shunt 100 mohm and Current_LSB 100 uA give Cal = trunc(0.04096 / (100e-6 * 0.1)) = 4096 exactly, so the
 * current register equals the shunt register and one count is 0.1 mA. */
#define TOMS_INA_SHUNT_UOHM 100000u
#define TOMS_INA_CURRENT_LSB_NA 100000u

/* ---- named constants (all UNMEASURED: first guesses to be tuned on the bench) --------------------- */
#define TOMS_INA_WINDOW 60u               /* samples in the min / max / average window (1 min at 1 Hz) */
#define TOMS_INA_CHG_ON_01MA (-500)       /* charging when the current stays at or below -50 mA ... */
#define TOMS_INA_CHG_OFF_01MA (-200)      /* ... and ends when it stays above -20 mA (hysteresis) */
#define TOMS_INA_CHG_HOLD_MS 3000u        /* each change must hold this long */
#define TOMS_INA_MAX_GAP_MS 5000u         /* a longer gap between good samples is not integrated across */
#define TOMS_INA_ERR_LIMIT 3u             /* failed samples in a row before the status says read error */
#define TOMS_INA_BACKOFF_MS 10000u        /* after a read error, try again this slowly (and stop at NOT_FITTED) */
#define TOMS_INA_REPROBE_MS 60000u        /* a part that was not found is looked for again this slowly */
#define TOMS_INA_UAH_DIV 36000            /* (0.1 mA * ms) per uAh: 1 uAh = 3600 mA*ms = 36000 * 0.1 mA*ms */

enum toms_ina_status {
	TOMS_INA_NOT_FITTED = 0,
	TOMS_INA_OK = 1,
	TOMS_INA_READ_ERROR = 2,
	TOMS_INA_POWERED_DOWN = 3, /* bench option: the chip is held in power-down to measure its own draw */
};

/* How the firmware reaches the part. Each call is ONE I2C transfer (a write of the register pointer
 * plus a 2-byte read in one repeated-start transaction, or a 3-byte write). There is no lock here on
 * purpose: the ESP32 I2C driver already serialises whole transfers (its transfer_sem), the INA219 is a
 * different address from the PN532, and a lock around a whole sample would only make a card read wait
 * for three transfers instead of one. The sampler therefore never holds anything across transfers. */
struct toms_ina_io {
	void *ctx;
	int (*read_reg)(void *ctx, uint8_t reg, uint16_t *val);
	int (*write_reg)(void *ctx, uint8_t reg, uint16_t val);
};

struct toms_ina {
	enum toms_ina_status status;
	uint32_t period_ms;
	bool have_last;
	uint32_t last_ms;

	uint16_t mv;
	int16_t cur;
	int16_t ring[TOMS_INA_WINDOW];
	uint8_t head;
	uint8_t count;

	int64_t charge_acc; /* (0.1 mA) * ms, signed, since boot */

	bool charging;
	bool enter_valid;
	uint32_t enter_ms;
	bool exit_valid;
	uint32_t exit_ms;

	uint8_t fails_in_row;
	uint16_t samples;   /* good samples since boot, saturating */
	uint16_t errors;    /* failed samples since boot, saturating */
	uint16_t reprogram; /* times the calibration had to be written again, saturating */
};

/* What the diag reply and the console line carry. */
struct toms_ina_snap {
	uint8_t status;
	bool charging;
	uint16_t mv;
	int16_t cur;
	int16_t min;
	int16_t max;
	int16_t avg;
	int32_t charge_uah;
	uint16_t samples;
};

/* ---- pure arithmetic --------------------------------------------------------------------------- */
/* Cal = trunc(0.04096 / (Current_LSB * R_shunt)) with the LSB in nA and R in micro-ohms; bit 0 of the
 * register is void (datasheet 8.6.4.1), so the value written has it cleared. 0 for a zero argument. */
uint16_t toms_ina_cal(uint32_t current_lsb_na, uint32_t r_shunt_uohm);

/* Bus register -> millivolts (>> 3, 4 mV per count) and its two flag bits. */
uint16_t toms_ina_bus_mv(uint16_t raw);
bool toms_ina_bus_cnvr(uint16_t raw);
bool toms_ina_bus_ovf(uint16_t raw);

/* Current register (two's complement) at `lsb_na` per count -> 0.1 mA, saturating to +-32767. */
int16_t toms_ina_current_01ma(uint16_t raw, uint32_t lsb_na);

/* ---- sampler ----------------------------------------------------------------------------------- */
void toms_ina_init(struct toms_ina *s, uint32_t period_ms);

/* Reset, check the part is an INA219 (reads back 0x399F after the reset), write the calibration and
 * the configuration, read both back. 0 on success (status OK, no samples yet). On any failure the
 * status stays NOT_FITTED and a negative errno comes back. With power_down the part is put to sleep
 * instead (status POWERED_DOWN). */
int toms_ina_probe(struct toms_ina *s, const struct toms_ina_io *io, bool power_down);

/* One sample. 0 = a good sample was taken. Otherwise: -EAGAIN not ready or the calibration had been
 * lost (rewritten), -EOVERFLOW the part flagged a math overflow, -EIO a register read failed,
 * -ENODEV not fitted or powered down. At most three transfers, each complete on its own.
 * now_ms is a 32-bit millisecond clock that may wrap. */
int toms_ina_sample(struct toms_ina *s, const struct toms_ina_io *io, uint32_t now_ms);

void toms_ina_snapshot(const struct toms_ina *s, struct toms_ina_snap *out);

/* Delay before the next step: the period while the part works, TOMS_INA_BACKOFF_MS after a read error,
 * TOMS_INA_REPROBE_MS while it is not fitted (the caller probes again), 0 = nothing more to do (held in
 * power-down on purpose). So a missing or broken part costs one short transfer every ten or sixty
 * seconds, never a busy loop. */
uint32_t toms_ina_next_delay_ms(const struct toms_ina *s);

/* ---- diag 0x09 reply and the console line --------------------------------------------------------- */
#define TOMS_INA_REPLY_OP 0x89u
#define TOMS_INA_REPLY_LEN 19u

/* [0] 0x89  [1] status  [2] flags (bit 0 charging)  [3..4] mV u16  [5..6] current i16  [7..8] min i16
 * [9..10] max i16  [11..12] avg i16  [13..16] charge uAh i32  [17..18] samples u16; all little-endian.
 * Returns 19, or -ENOSPC. charging is forced to 0 unless the status is OK. */
int toms_ina_encode_reply(uint8_t *buf, size_t cap, const struct toms_ina_snap *snap);

/* "INA ok mv=3987 i=-123.4mA chg=1 min=-130.2 max=-100.0 avg=-118.9 q=-45uAh n=42": numbers only.
 * Returns the length, or -ENOSPC. NUL-terminated when it fits. */
int toms_ina_format_line(char *buf, size_t cap, const struct toms_ina_snap *snap);

#endif /* TOMS_INA219_H */
