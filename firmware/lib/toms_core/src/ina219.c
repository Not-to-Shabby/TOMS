#include <toms/ina219.h>

#include <errno.h>
#include <stdio.h>
#include <string.h>

#define PUT_U16(p, v)                                                                             \
	do {                                                                                      \
		(p)[0] = (uint8_t)(v);                                                            \
		(p)[1] = (uint8_t)((v) >> 8);                                                     \
	} while (0)

static void sat_inc(uint16_t *c)
{
	if (*c != 0xFFFFu) {
		(*c)++;
	}
}

/* ---------------------------------------------------------------------------- pure arithmetic */
uint16_t toms_ina_cal(uint32_t current_lsb_na, uint32_t r_shunt_uohm)
{
	/* 0.04096 / (lsb[A] * r[ohm]) with lsb = n * 1e-9 and r = u * 1e-6:
	 *   = 0.04096 / (n * u * 1e-15) = 4.096e13 / (n * u)
	 * computed in 64 bits; the product n * u is at most 2^64 only for absurd inputs. */
	if (current_lsb_na == 0 || r_shunt_uohm == 0) {
		return 0;
	}
	uint64_t den = (uint64_t)current_lsb_na * (uint64_t)r_shunt_uohm;
	uint64_t cal = 40960000000000ull / den;

	if (cal > 0xFFFEu) {
		cal = 0xFFFEu; /* FS15:FS1 only; the register would otherwise wrap */
	}
	return (uint16_t)(cal & 0xFFFEu); /* bit 0 is void and always reads 0 */
}

uint16_t toms_ina_bus_mv(uint16_t raw)
{
	return (uint16_t)((uint32_t)(raw >> 3) * 4u);
}

bool toms_ina_bus_cnvr(uint16_t raw)
{
	return (raw & TOMS_INA_BUS_CNVR) != 0;
}

bool toms_ina_bus_ovf(uint16_t raw)
{
	return (raw & TOMS_INA_BUS_OVF) != 0;
}

int16_t toms_ina_current_01ma(uint16_t raw, uint32_t lsb_na)
{
	int32_t counts = (int16_t)raw; /* two's complement; the cast is the sign extension */
	int64_t v = ((int64_t)counts * (int64_t)lsb_na) / 100000; /* 0.1 mA = 100000 nA, truncating toward 0 */

	if (v > 32767) {
		return 32767;
	}
	if (v < -32767) {
		return -32767;
	}
	return (int16_t)v;
}

/* ---------------------------------------------------------------------------- sampler */
void toms_ina_init(struct toms_ina *s, uint32_t period_ms)
{
	memset(s, 0, sizeof(*s));
	s->status = TOMS_INA_NOT_FITTED;
	s->period_ms = period_ms;
}

int toms_ina_probe(struct toms_ina *s, const struct toms_ina_io *io, bool power_down)
{
	if (s == NULL || io == NULL || io->read_reg == NULL || io->write_reg == NULL) {
		return -EINVAL;
	}
	s->status = TOMS_INA_NOT_FITTED;

	uint16_t v = 0;
	int rc = io->write_reg(io->ctx, TOMS_INA_REG_CONFIG, TOMS_INA_CONFIG_RST);

	if (rc == 0) {
		rc = io->read_reg(io->ctx, TOMS_INA_REG_CONFIG, &v);
	}
	if (rc != 0) {
		return rc < 0 ? rc : -EIO; /* NACK: nothing at the address */
	}
	if (v != TOMS_INA_CONFIG_RESET_VALUE) {
		return -ENODEV; /* something answered, but it is not an INA219 */
	}

	uint16_t cal = toms_ina_cal(TOMS_INA_CURRENT_LSB_NA, TOMS_INA_SHUNT_UOHM);
	uint16_t cfg = power_down ? TOMS_INA_CONFIG_POWER_DOWN : TOMS_INA_CONFIG;

	rc = io->write_reg(io->ctx, TOMS_INA_REG_CAL, cal);
	if (rc == 0) {
		rc = io->write_reg(io->ctx, TOMS_INA_REG_CONFIG, cfg);
	}
	if (rc == 0) {
		uint16_t rb = 0;

		rc = io->read_reg(io->ctx, TOMS_INA_REG_CAL, &rb);
		if (rc == 0 && rb != cal) {
			rc = -EIO;
		}
	}
	if (rc == 0) {
		uint16_t rb = 0;

		rc = io->read_reg(io->ctx, TOMS_INA_REG_CONFIG, &rb);
		if (rc == 0 && rb != cfg) {
			rc = -EIO;
		}
	}
	if (rc != 0) {
		return rc < 0 ? rc : -EIO;
	}
	s->status = power_down ? TOMS_INA_POWERED_DOWN : TOMS_INA_OK;
	return 0;
}

static int16_t clamp16(int64_t v)
{
	return v > 32767 ? 32767 : (v < -32767 ? -32767 : (int16_t)v);
}

static void update_charging(struct toms_ina *s, int16_t cur, uint32_t now_ms)
{
	if (!s->charging) {
		if (cur <= TOMS_INA_CHG_ON_01MA) {
			if (!s->enter_valid) {
				s->enter_valid = true;
				s->enter_ms = now_ms;
			} else if (now_ms - s->enter_ms >= TOMS_INA_CHG_HOLD_MS) {
				s->charging = true;
				s->enter_valid = false;
				s->exit_valid = false;
			}
		} else {
			s->enter_valid = false; /* any sample above the threshold restarts the hold */
		}
	} else {
		if (cur > TOMS_INA_CHG_OFF_01MA) {
			if (!s->exit_valid) {
				s->exit_valid = true;
				s->exit_ms = now_ms;
			} else if (now_ms - s->exit_ms >= TOMS_INA_CHG_HOLD_MS) {
				s->charging = false;
				s->exit_valid = false;
				s->enter_valid = false;
			}
		} else {
			s->exit_valid = false;
		}
	}
}

static void fail(struct toms_ina *s)
{
	sat_inc(&s->errors);
	if (s->fails_in_row < 255u) {
		s->fails_in_row++;
	}
	if (s->fails_in_row >= TOMS_INA_ERR_LIMIT) {
		s->status = TOMS_INA_READ_ERROR;
		s->enter_valid = false; /* no flag change on data we cannot trust */
		s->exit_valid = false;
	}
	s->have_last = false; /* the next good sample must not integrate across the gap */
}

int toms_ina_sample(struct toms_ina *s, const struct toms_ina_io *io, uint32_t now_ms)
{
	if (s == NULL || io == NULL) {
		return -EINVAL;
	}
	if (s->status == TOMS_INA_NOT_FITTED || s->status == TOMS_INA_POWERED_DOWN) {
		return -ENODEV;
	}

	uint16_t bus = 0, cur_raw = 0, cal = 0;
	int rc = io->read_reg(io->ctx, TOMS_INA_REG_BUS, &bus);

	if (rc == 0) {
		rc = io->read_reg(io->ctx, TOMS_INA_REG_CURRENT, &cur_raw);
	}
	if (rc == 0) {
		rc = io->read_reg(io->ctx, TOMS_INA_REG_CAL, &cal);
	}
	if (rc != 0) {
		fail(s);
		return -EIO;
	}

	/* The calibration register is volatile: if it no longer holds what we wrote (a brown-out or a bus
	 * glitch reset the part), the current register is meaningless. Write it again and try next time. */
	uint16_t want = toms_ina_cal(TOMS_INA_CURRENT_LSB_NA, TOMS_INA_SHUNT_UOHM);

	if (cal != want) {
		int wc = io->write_reg(io->ctx, TOMS_INA_REG_CAL, want);

		if (wc == 0) {
			wc = io->write_reg(io->ctx, TOMS_INA_REG_CONFIG, TOMS_INA_CONFIG);
		}
		sat_inc(&s->reprogram);
		fail(s);
		return wc == 0 ? -EAGAIN : -EIO;
	}

	if (!toms_ina_bus_cnvr(bus)) {
		/* No conversion has finished yet (just powered, just reprogrammed). The registers hold the
		 * previous value or zero: not a sample, and not an error either. */
		s->have_last = false;
		return -EAGAIN;
	}
	if (toms_ina_bus_ovf(bus)) {
		/* "current and power data may be meaningless" (datasheet 8.6.3.2): do not use it */
		fail(s);
		return -EOVERFLOW;
	}

	/* a good sample */
	s->fails_in_row = 0;
	s->status = TOMS_INA_OK;
	s->mv = toms_ina_bus_mv(bus);
	s->cur = toms_ina_current_01ma(cur_raw, TOMS_INA_CURRENT_LSB_NA);

	s->ring[s->head] = s->cur;
	s->head = (uint8_t)((s->head + 1u) % TOMS_INA_WINDOW);
	if (s->count < TOMS_INA_WINDOW) {
		s->count++;
	}

	if (s->have_last) {
		uint32_t dt = now_ms - s->last_ms;

		if (dt <= TOMS_INA_MAX_GAP_MS) {
			s->charge_acc += (int64_t)s->cur * (int64_t)dt; /* the 0.1 mA reading holds over dt */
		}
	}
	s->have_last = true;
	s->last_ms = now_ms;
	sat_inc(&s->samples);

	update_charging(s, s->cur, now_ms);
	return 0;
}

void toms_ina_snapshot(const struct toms_ina *s, struct toms_ina_snap *out)
{
	memset(out, 0, sizeof(*out));
	out->status = (uint8_t)s->status;
	out->samples = s->samples;
	if (s->status != TOMS_INA_OK && s->count == 0) {
		return;
	}
	out->charging = s->charging && s->status == TOMS_INA_OK;
	out->mv = s->mv;
	out->cur = s->cur;
	if (s->count > 0) {
		int16_t lo = s->ring[0], hi = s->ring[0];
		int32_t sum = 0;

		for (uint8_t i = 0; i < s->count; i++) {
			int16_t v = s->ring[i];

			if (v < lo) {
				lo = v;
			}
			if (v > hi) {
				hi = v;
			}
			sum += v;
		}
		out->min = lo;
		out->max = hi;
		out->avg = clamp16(sum / (int32_t)s->count);
	}
	/* charge_acc is in (0.1 mA) * ms; 36000 of those make one uAh. */
	int64_t uah = s->charge_acc / TOMS_INA_UAH_DIV;

	out->charge_uah = uah > 2147483647ll ? 2147483647 : (uah < -2147483647ll ? -2147483647 : (int32_t)uah);
}

uint32_t toms_ina_next_delay_ms(const struct toms_ina *s)
{
	switch (s->status) {
	case TOMS_INA_OK:
		return s->period_ms;
	case TOMS_INA_READ_ERROR:
		return TOMS_INA_BACKOFF_MS;
	case TOMS_INA_NOT_FITTED:
		return TOMS_INA_REPROBE_MS;
	default: /* POWERED_DOWN: held on purpose, nothing more to do */
		return 0;
	}
}

int toms_ina_encode_reply(uint8_t *buf, size_t cap, const struct toms_ina_snap *snap)
{
	if (buf == NULL || snap == NULL) {
		return -EINVAL;
	}
	if (cap < TOMS_INA_REPLY_LEN) {
		return -ENOSPC;
	}
	buf[0] = TOMS_INA_REPLY_OP;
	buf[1] = snap->status;
	buf[2] = (uint8_t)((snap->charging && snap->status == TOMS_INA_OK) ? 1u : 0u);
	PUT_U16(&buf[3], snap->mv);
	PUT_U16(&buf[5], (uint16_t)snap->cur);
	PUT_U16(&buf[7], (uint16_t)snap->min);
	PUT_U16(&buf[9], (uint16_t)snap->max);
	PUT_U16(&buf[11], (uint16_t)snap->avg);
	uint32_t q = (uint32_t)snap->charge_uah;

	buf[13] = (uint8_t)q;
	buf[14] = (uint8_t)(q >> 8);
	buf[15] = (uint8_t)(q >> 16);
	buf[16] = (uint8_t)(q >> 24);
	PUT_U16(&buf[17], snap->samples);
	return (int)TOMS_INA_REPLY_LEN;
}

/* "-123.4": a signed 0.1 mA value as text, no floating point, no locale. */
static int fmt_tenths(char *out, size_t cap, int32_t v)
{
	uint32_t a = v < 0 ? (uint32_t)(-(int64_t)v) : (uint32_t)v;

	return snprintf(out, cap, "%s%u.%u", v < 0 ? "-" : "", (unsigned int)(a / 10u),
			(unsigned int)(a % 10u));
}

int toms_ina_format_line(char *buf, size_t cap, const struct toms_ina_snap *snap)
{
	static const char *const names[] = {"not-fitted", "ok", "read-error", "powered-down"};
	const char *st = snap->status < 4u ? names[snap->status] : "unknown";
	char c[16], lo[16], hi[16], av[16];

	if (buf == NULL || cap == 0) {
		return -EINVAL;
	}
	fmt_tenths(c, sizeof(c), snap->cur);
	fmt_tenths(lo, sizeof(lo), snap->min);
	fmt_tenths(hi, sizeof(hi), snap->max);
	fmt_tenths(av, sizeof(av), snap->avg);
	int n = snprintf(buf, cap, "INA %s mv=%u i=%smA chg=%u min=%s max=%s avg=%s q=%lduAh n=%u", st,
			 (unsigned int)snap->mv, c, snap->charging ? 1u : 0u, lo, hi, av,
			 (long)snap->charge_uah, (unsigned int)snap->samples);

	if (n < 0 || (size_t)n >= cap) {
		return -ENOSPC;
	}
	return n;
}
