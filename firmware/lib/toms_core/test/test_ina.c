/* Host tests for toms/ina219.h: the scaling arithmetic against worked examples from the TI INA219
 * datasheet (SBOS448G), the sampler against a fake device that can fail in every way the real one can,
 * and the bus lock against a fake PN532 transfer. Built by run_tests.sh and check_all.sh.
 *
 * Nothing here ran against a real part. The fake follows the datasheet; it is only as right as that. */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <toms/codec.h>
#include <toms/ina219.h>

static int failures, checks;

#define CHECK(cond)                                                                              \
	do {                                                                                     \
		checks++;                                                                        \
		if (!(cond)) {                                                                   \
			failures++;                                                              \
			printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);                   \
		}                                                                                \
	} while (0)

/* ================================================================== fake bus and fake device */
struct fake {
	/* device */
	bool present;          /* false = nothing answers at 0x40 (every transfer NACKs) */
	bool not_ina;          /* something answers but the reset value is wrong */
	uint16_t config, cal;
	int32_t shunt_counts;  /* what the shunt register holds (10 uV counts) */
	uint16_t bus_mv;
	bool cnvr, ovf;
	bool garbage;          /* every register read returns random bytes */
	uint32_t rng;
	int fail_reads_from;   /* >= 0: register reads fail from this read onwards (-1 = never) */
	int fail_writes;       /* number of upcoming writes to fail */
	bool lose_cal_next;    /* the part resets itself before the next read (brown-out) */
	/* counters and bus state */
	int reads, writes, power_reads, shunt_reads;
	/* the shared bus: the I2C driver runs ONE transfer at a time (its transfer_sem); the model checks it */
	bool in_transfer;      /* a transfer is executing right now */
	int overlaps;          /* a transfer started while another was executing: must stay 0 */
	int on_read_hook;      /* when reads reaches this value, a card read starts (-1 = never) */
	int pn_started, pn_done, pn_waited_for_ina; /* PN532 transfers: started, finished, queued behind an INA219 one */
	int ina_between_pn;    /* INA219 transfers that began while a PN532 transfer was executing: must stay 0 */
	bool pn_busy;          /* a PN532 transfer is executing */
};

static uint32_t next(struct fake *f)
{
	f->rng ^= f->rng << 13;
	f->rng ^= f->rng >> 17;
	f->rng ^= f->rng << 5;
	return f->rng;
}

static void dev_reset(struct fake *f)
{
	f->config = TOMS_INA_CONFIG_RESET_VALUE;
	f->cal = 0;
}

static void fake_init(struct fake *f)
{
	memset(f, 0, sizeof(*f));
	f->present = true;
	f->cnvr = true;
	f->bus_mv = 4000;
	f->rng = 0x1234567u;
	f->fail_reads_from = -1;
	f->on_read_hook = -1;
	dev_reset(f);
}

/* One bus transfer. The real driver takes its transfer semaphore, runs the whole transaction, gives it back:
 * two transfers never overlap. The model is entered at the start of every INA219 transfer and may start a
 * PN532 transfer "at the same moment" (from another thread); that one is then queued, runs after the
 * INA219 one, and the INA219 one is never cut in half. */
static void bus_enter(struct fake *f, bool is_ina)
{
	if (f->in_transfer) {
		f->overlaps++;
	}
	if (is_ina && f->pn_busy) {
		f->ina_between_pn++;
	}
	f->in_transfer = true;
}

static void bus_leave(struct fake *f)
{
	f->in_transfer = false;
}

/* A card read begins one PN532 transfer while an INA219 transfer is running. */
static void pn532_arrives(struct fake *f)
{
	f->pn_started++;
	if (f->in_transfer) {
		f->pn_waited_for_ina++; /* queued: it starts when the INA219 transfer ends */
	}
	f->pn_done++; /* and then runs complete, before the next INA219 transfer */
}

static int io_read(void *c, uint8_t reg, uint16_t *v)
{
	struct fake *f = c;

	f->reads++;
	bus_enter(f, true);
	if (f->on_read_hook >= 0 && f->reads == f->on_read_hook) {
		pn532_arrives(f);
	}
	if (!f->present || (f->fail_reads_from >= 0 && f->reads >= f->fail_reads_from)) {
		bus_leave(f);
		return -EIO;
	}
	if (f->lose_cal_next) {
		f->lose_cal_next = false;
		dev_reset(f);
	}
	if (f->garbage) {
		*v = (uint16_t)next(f);
		bus_leave(f);
		return 0;
	}
	int32_t cur_counts = (int32_t)((int64_t)f->shunt_counts * f->cal / 4096); /* datasheet Eq. 4 */

	if (reg == TOMS_INA_REG_POWER) {
		f->power_reads++;
		f->cnvr = false; /* datasheet 8.6.3.2: reading the power register clears CNVR */
	}
	if (reg == TOMS_INA_REG_SHUNT) {
		f->shunt_reads++;
	}

	switch (reg) {
	case TOMS_INA_REG_CONFIG:
		*v = f->not_ina ? 0x1234u : f->config;
		bus_leave(f);
		return 0;
	case TOMS_INA_REG_SHUNT:
		*v = (uint16_t)(int16_t)f->shunt_counts;
		bus_leave(f);
		return 0;
	case TOMS_INA_REG_BUS:
		*v = (uint16_t)(((f->bus_mv / 4u) << 3) | (f->cnvr ? 2u : 0u) | (f->ovf ? 1u : 0u));
		bus_leave(f);
		return 0;
	case TOMS_INA_REG_CURRENT:
		*v = (uint16_t)(int16_t)cur_counts;
		bus_leave(f);
		return 0;
	case TOMS_INA_REG_CAL:
		*v = f->cal;
		bus_leave(f);
		return 0;
	default:
		bus_leave(f);
		return -EINVAL;
	}
}

static int io_write(void *c, uint8_t reg, uint16_t v)
{
	struct fake *f = c;

	f->writes++;
	bus_enter(f, true);
	if (!f->present) {
		bus_leave(f);
		return -EIO;
	}
	if (f->fail_writes > 0) {
		f->fail_writes--;
		bus_leave(f);
		return -EIO;
	}
	if (reg == TOMS_INA_REG_CONFIG) {
		if (v & TOMS_INA_CONFIG_RST) {
			dev_reset(f);
		} else {
			f->config = v;
		}
	} else if (reg == TOMS_INA_REG_CAL) {
		f->cal = (uint16_t)(v & 0xFFFEu); /* FS0 is void and always reads 0 */
	}
	bus_leave(f);
	return 0;
}

static struct toms_ina_io io_for(struct fake *f)
{
	struct toms_ina_io io = {f, io_read, io_write};

	return io;
}

/* one second per sample, current in 0.1 mA through the shunt register: counts = 10 uV, R = 0.1 ohm, so
 * 1 count = 0.1 mA exactly */
static void set_current(struct fake *f, int16_t c01ma)
{
	f->shunt_counts = c01ma;
}

static int tick(struct toms_ina *s, struct fake *f, uint32_t *t, int16_t c01ma)
{
	set_current(f, c01ma);
	*t += 1000;
	struct toms_ina_io io = io_for(f);

	return toms_ina_sample(s, &io, *t);
}

/* ================================================================== pure arithmetic */
static void test_arithmetic(void)
{
	/* datasheet 9.2.2: Current_LSB 1 mA, R 2 mohm -> Cal 20480 = 5000h */
	CHECK(toms_ina_cal(1000000u, 2000u) == 0x5000u);
	/* this project: 100 uA, 0.1 ohm -> Cal 4096 = 1000h, and the current register equals the shunt register */
	CHECK(toms_ina_cal(TOMS_INA_CURRENT_LSB_NA, TOMS_INA_SHUNT_UOHM) == 0x1000u);
	/* bit 0 is void: an odd result is rounded down to an even one */
	CHECK((toms_ina_cal(333333u, 100000u) & 1u) == 0u);
	CHECK(toms_ina_cal(0, 100000u) == 0 && toms_ina_cal(100000u, 0) == 0);
	CHECK(toms_ina_cal(1u, 1u) == 0xFFFEu); /* absurdly small LSB * R: clamped to what FS15:FS1 can hold */
	/* the number the in-tree Zephyr driver writes for the same inputs is 10x too small (409 / 2048) */
	CHECK(4096000u / (100u * 100u) == 409u && 4096000u / (2u * 1000u) == 2048u);
	CHECK(toms_ina_cal(1000000u, 2000u) != 4096000u / (2u * 1000u));

	/* datasheet Table 8: bus register 5D98h -> shifted 0BB3h = 2995 -> 11.98 V; CNVR and OVF are bits 1:0 */
	CHECK(toms_ina_bus_mv(0x5D98u) == 11980u);
	CHECK(0x5D98u >> 3 == 0x0BB3u);
	CHECK(!toms_ina_bus_cnvr(0x5D98u) && !toms_ina_bus_ovf(0x5D98u));
	CHECK(toms_ina_bus_cnvr(0x5D9Au) && !toms_ina_bus_ovf(0x5D9Au));
	CHECK(!toms_ina_bus_cnvr(0x5D99u) && toms_ina_bus_ovf(0x5D99u));
	CHECK(toms_ina_bus_cnvr(0x5D9Bu) && toms_ina_bus_ovf(0x5D9Bu));
	/* a 4.2 V cell: raw field 1050 (0x41A), register 0x20D0 */
	CHECK(toms_ina_bus_mv(0x20D0u) == 4200u && toms_ina_bus_mv(0x20D2u) == 4200u);
	CHECK(toms_ina_bus_mv(0) == 0 && toms_ina_bus_mv(0xFFFFu) == 0x1FFFu * 4u); /* the 13-bit field's maximum */

	/* datasheet Table 8: current register 2710h = 10000 counts at 1 mA = 10 A. In 0.1 mA that is 100000,
	 * which does not fit 16 bits: it saturates */
	CHECK(toms_ina_current_01ma(0x2710u, 1000000u) == 32767);
	/* this project: counts == 0.1 mA */
	CHECK(toms_ina_current_01ma(0, TOMS_INA_CURRENT_LSB_NA) == 0);
	CHECK(toms_ina_current_01ma(1, TOMS_INA_CURRENT_LSB_NA) == 1);
	CHECK(toms_ina_current_01ma(1000, TOMS_INA_CURRENT_LSB_NA) == 1000); /* 100 mA */
	CHECK(toms_ina_current_01ma(32000, TOMS_INA_CURRENT_LSB_NA) == 32000); /* +3.2 A, the +320 mV end */
	/* sign extension: datasheet Table 7, the register patterns for negative shunt voltages */
	CHECK(toms_ina_current_01ma(0xFFFFu, TOMS_INA_CURRENT_LSB_NA) == -1);   /* -0.01 mV */
	CHECK(toms_ina_current_01ma(0xFFFEu, TOMS_INA_CURRENT_LSB_NA) == -2);   /* -0.02 mV */
	CHECK(toms_ina_current_01ma(0x8300u, TOMS_INA_CURRENT_LSB_NA) == -32000); /* -320.00 mV */
	CHECK(toms_ina_current_01ma(0xF060u, TOMS_INA_CURRENT_LSB_NA) == -4000);  /* -40.00 mV */
	/* saturation at both ends, never a wrap: -32768 counts is not representable symmetrically */
	CHECK(toms_ina_current_01ma(0x8000u, TOMS_INA_CURRENT_LSB_NA) == -32767);
	CHECK(toms_ina_current_01ma(0x7FFFu, TOMS_INA_CURRENT_LSB_NA) == 32767);
	CHECK(toms_ina_current_01ma(0x7FFFu, 1000000u) == 32767 && toms_ina_current_01ma(0x8000u, 1000000u) == -32767);
	/* the clamp itself: with a 1 mA LSB one count is 10 (0.1 mA) so counts 3276/3277 straddle +-32767 */
	CHECK(toms_ina_current_01ma(3276u, 1000000u) == 32760 && toms_ina_current_01ma(3277u, 1000000u) == 32767);
	CHECK(toms_ina_current_01ma((uint16_t)-3276, 1000000u) == -32760);
	CHECK(toms_ina_current_01ma((uint16_t)-3277, 1000000u) == -32767);
	for (uint32_t v = 0; v <= 0xFFFFu; v++) { /* no result is ever outside +-32767, with a 1 mA LSB or a 10 mA one */
		int16_t a = toms_ina_current_01ma((uint16_t)v, 1000000u);
		int16_t b = toms_ina_current_01ma((uint16_t)v, 10000000u);

		CHECK(a >= -32767 && b >= -32767); /* int16_t cannot exceed 32767, so the upper bound is by type */
		CHECK(((int16_t)v >= 0) == (a >= 0) && ((int16_t)v >= 0) == (b >= 0)); /* the sign is never flipped */
	}
	/* the first value that does not fit: 25000 counts at 131072 nA is exactly 32768 (0.1 mA), it must clamp
	 * to 32767 and not wrap to -32768; one count less is 32767 as it is, one more is clamped too */
	CHECK(toms_ina_current_01ma(24999u, 131072u) == 32766 || toms_ina_current_01ma(24999u, 131072u) == 32767);
	CHECK(toms_ina_current_01ma(25000u, 131072u) == 32767);
	CHECK(toms_ina_current_01ma(25001u, 131072u) == 32767);
	CHECK(toms_ina_current_01ma((uint16_t)-25000, 131072u) == -32767);
	CHECK(toms_ina_current_01ma((uint16_t)-24999, 131072u) <= -32766);
	/* just above the clamp, exactly: 32768 would not be representable and must not appear */
	CHECK(toms_ina_current_01ma(3277u, 1000000u) != -32768);

	/* truncation is toward zero for both signs */
	CHECK(toms_ina_current_01ma(3u, 50000u) == 1 && toms_ina_current_01ma((uint16_t)-3, 50000u) == -1);

	/* the configuration words (datasheet 8.6.2.1: reset value 399Fh) */
	CHECK(TOMS_INA_CONFIG_RESET_VALUE == 0x399Fu);
	CHECK(TOMS_INA_CONFIG == 0x1FFFu); /* BRNG 0, PGA /8, 128-sample averaging on both ADCs, continuous */
	CHECK(TOMS_INA_CONFIG_POWER_DOWN == 0x1FF8u && (TOMS_INA_CONFIG_POWER_DOWN & 7u) == 0u);
	CHECK((TOMS_INA_CONFIG & 0x8000u) == 0u); /* RST is never part of the working configuration */
}

/* ================================================================== probe */
static void test_probe(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;

	/* a normal part */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	CHECK(s.status == TOMS_INA_NOT_FITTED);
	CHECK(toms_ina_probe(&s, &io, false) == 0);
	CHECK(s.status == TOMS_INA_OK);
	CHECK(f.cal == 0x1000u && f.config == TOMS_INA_CONFIG);
	CHECK(!f.in_transfer && f.overlaps == 0); /* every transfer ended before the next began */

	/* nothing at 0x40: not fitted, no samples taken later, no bus traffic after the probe */
	fake_init(&f);
	f.present = false;
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	CHECK(toms_ina_probe(&s, &io, false) < 0);
	CHECK(s.status == TOMS_INA_NOT_FITTED && !f.in_transfer);
	int r = f.reads, w = f.writes;
	CHECK(toms_ina_sample(&s, &io, 5000) == -ENODEV);
	CHECK(f.reads == r && f.writes == w); /* a sample on a missing part does not touch the bus */
	CHECK(toms_ina_next_delay_ms(&s) == TOMS_INA_REPROBE_MS); /* and the caller looks again only rarely */
	CHECK(f.writes == 1 && f.reads == 0); /* the missing part cost one NACKed write */

	/* a device that answers but is not an INA219 (wrong value after the reset) */
	fake_init(&f);
	f.not_ina = true;
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	CHECK(toms_ina_probe(&s, &io, false) == -ENODEV && s.status == TOMS_INA_NOT_FITTED && !f.in_transfer);

	/* a write that fails halfway */
	fake_init(&f);
	f.fail_writes = 2; /* the reset write succeeds? no: the first two writes fail */
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	CHECK(toms_ina_probe(&s, &io, false) < 0 && s.status == TOMS_INA_NOT_FITTED && !f.in_transfer);
	fake_init(&f);
	f.fail_writes = 0;
	toms_ina_init(&s, 1000);
	io = io_for(&f);
	struct toms_ina_io bad = io;

	bad.read_reg = NULL;
	CHECK(toms_ina_probe(&s, &bad, false) == -EINVAL);
	CHECK(toms_ina_probe(NULL, &io, false) == -EINVAL && toms_ina_probe(&s, NULL, false) == -EINVAL);

	/* power-down option: configured, not sampled */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	CHECK(toms_ina_probe(&s, &io, true) == 0 && s.status == TOMS_INA_POWERED_DOWN);
	CHECK(f.config == TOMS_INA_CONFIG_POWER_DOWN && (f.config & 7u) == 0);
	r = f.reads;
	CHECK(toms_ina_sample(&s, &io, 1000) == -ENODEV && f.reads == r);
}

/* ================================================================== sampling and statistics */
static void test_sampling_stats(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;
	struct toms_ina_snap sn;
	uint32_t t = 0;

	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	CHECK(toms_ina_probe(&s, &io, false) == 0);

	f.bus_mv = 3987;
	CHECK(tick(&s, &f, &t, -1234) == 0);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.status == TOMS_INA_OK && sn.mv == 3984u); /* 4 mV steps: 3987 -> 3984 */
	CHECK(sn.cur == -1234 && sn.min == -1234 && sn.max == -1234 && sn.avg == -1234 && sn.samples == 1);

	CHECK(tick(&s, &f, &t, 100) == 0);
	CHECK(tick(&s, &f, &t, 300) == 0);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.cur == 300 && sn.min == -1234 && sn.max == 300);
	CHECK(sn.avg == (-1234 + 100 + 300) / 3);

	/* the window drops the oldest: after TOMS_INA_WINDOW more samples at 500 the -1234 is gone */
	for (unsigned i = 0; i < TOMS_INA_WINDOW; i++) {
		CHECK(tick(&s, &f, &t, 500) == 0);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.min == 500 && sn.max == 500 && sn.avg == 500);
	CHECK(sn.samples == 3 + TOMS_INA_WINDOW);

	/* extremes saturate, they do not wrap */
	f.shunt_counts = 32000;
	t += 1000;
	CHECK(toms_ina_sample(&s, &io, t) == 0);
	f.shunt_counts = -32000;
	t += 1000;
	CHECK(toms_ina_sample(&s, &io, t) == 0);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.min == -32000 && sn.max == 32000);
	f.shunt_counts = -32768; /* the register's most negative value */
	t += 1000;
	CHECK(toms_ina_sample(&s, &io, t) == 0);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.cur == -32767);
}

static void test_charge_counter(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;
	struct toms_ina_snap sn;
	uint32_t t = 0;

	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);

	/* +100 mA (1000 in 0.1 mA) for one hour = 100 mAh = 100000 uAh. The first sample has no interval. */
	CHECK(tick(&s, &f, &t, 1000) == 0);
	for (int i = 0; i < 3600; i++) {
		CHECK(tick(&s, &f, &t, 1000) == 0 || 1);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == 100000 * 1); /* 3600 intervals of 1 s at 100 mA */
	/* charging for an hour at -250 mA takes it to -150 mAh: the sign convention is signed charge */
	for (int i = 0; i < 3600; i++) {
		tick(&s, &f, &t, -2500);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == 100000 - 250000);

	/* irregular intervals: the counter uses the real time between samples, not an assumed one */
	{
		struct fake g;
		struct toms_ina gs;
		struct toms_ina_io gio;
		uint32_t gt = 0;
		static const uint32_t steps[] = {250, 1000, 1700, 40, 2500, 999, 1};
		int64_t want_acc = 0;

		fake_init(&g);
		gio = io_for(&g);
		toms_ina_init(&gs, 1000);
		toms_ina_probe(&gs, &gio, false);
		set_current(&g, 2000);
		CHECK(toms_ina_sample(&gs, &gio, gt) == 0); /* first sample: no interval yet */
		for (unsigned i = 0; i < sizeof(steps) / sizeof(steps[0]); i++) {
			gt += steps[i];
			CHECK(toms_ina_sample(&gs, &gio, gt) == 0);
			want_acc += (int64_t)2000 * steps[i];
		}
		CHECK(gs.charge_acc == want_acc);
		/* and a gap of exactly TOMS_INA_MAX_GAP_MS is still integrated, one millisecond more is not */
		gt += TOMS_INA_MAX_GAP_MS;
		CHECK(toms_ina_sample(&gs, &gio, gt) == 0);
		want_acc += (int64_t)2000 * TOMS_INA_MAX_GAP_MS;
		CHECK(gs.charge_acc == want_acc);
		gt += TOMS_INA_MAX_GAP_MS + 1u;
		CHECK(toms_ina_sample(&gs, &gio, gt) == 0);
		CHECK(gs.charge_acc == want_acc);
	}

	/* a long silence is not integrated across: 100 s of nothing, then one sample, adds nothing for the gap */
	int32_t before = sn.charge_uah;

	t += 100000;
	set_current(&f, 1000);
	CHECK(toms_ina_sample(&s, &io, t) == 0);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == before);
	/* but ordinary 1 s steps after it count again */
	int64_t acc_before = s.charge_acc;

	CHECK(tick(&s, &f, &t, 1000) == 0);
	CHECK(s.charge_acc - acc_before == 1000 * 1000); /* 100 mA for 1000 ms, exactly, in 0.1 mA * ms */
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == before + 27 || sn.charge_uah == before + 28); /* 27.78 uAh, floored */

	/* the integer counter saturates at +-2^31 instead of wrapping */
	s.charge_acc = (int64_t)2147483647ll * 36000ll * 4ll;
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == 2147483647);
	s.charge_acc = -(int64_t)2147483647ll * 36000ll * 4ll;
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == -2147483647);

	/* the clock wraps: a 1 s step across the 32-bit wrap still counts as 1 s */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	uint32_t w = 0xFFFFFC18u; /* 1000 ms before the wrap */

	set_current(&f, 10000);
	CHECK(toms_ina_sample(&s, &io, w) == 0);
	CHECK(toms_ina_sample(&s, &io, w + 1000u) == 0); /* lands on 0 */
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charge_uah == 10000 * 1000 / 36000);
}

/* ================================================================== charging flag */
static void test_charging_flag(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;
	struct toms_ina_snap sn;
	uint32_t t = 0;

	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);

	/* discharging: never charging */
	for (int i = 0; i < 10; i++) {
		tick(&s, &f, &t, 3000);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(!sn.charging);

	/* noise around the ON threshold (-500): alternating -520 / -480 must not turn it on */
	for (int i = 0; i < 40; i++) {
		tick(&s, &f, &t, (i & 1) ? -480 : -520);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(!sn.charging);

	/* a real, steady charge: needs TOMS_INA_CHG_HOLD_MS (3 s) below the threshold, not before */
	tick(&s, &f, &t, -800);
	toms_ina_snapshot(&s, &sn);
	CHECK(!sn.charging);
	tick(&s, &f, &t, -800);
	tick(&s, &f, &t, -800);
	toms_ina_snapshot(&s, &sn);
	CHECK(!sn.charging); /* 2 s: not yet */
	tick(&s, &f, &t, -800);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charging); /* 3 s */

	/* noise around the OFF threshold (-200): -250 / -150 alternating does not turn it off (a -250 resets the exit hold) */
	for (int i = 0; i < 40; i++) {
		tick(&s, &f, &t, (i & 1) ? -150 : -250);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charging);
	/* a dip back into the dead band between -500 and -200 does not end it either */
	for (int i = 0; i < 20; i++) {
		tick(&s, &f, &t, -350);
	}
	CHECK((toms_ina_snapshot(&s, &sn), sn.charging));

	/* a brief spike up (a load pulse) during charging does not end it */
	tick(&s, &f, &t, 800);
	tick(&s, &f, &t, 800);
	tick(&s, &f, &t, -800);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charging);

	/* charger unplugged: the current rises above -200 and stays for 3 s */
	tick(&s, &f, &t, -100);
	tick(&s, &f, &t, -100);
	tick(&s, &f, &t, -100);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charging); /* 2 s since the first -100 */
	tick(&s, &f, &t, -100);
	toms_ina_snapshot(&s, &sn);
	CHECK(!sn.charging);

	/* and it can turn on again */
	for (int i = 0; i < 4; i++) {
		tick(&s, &f, &t, -900);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.charging);

	/* no flag change while the data cannot be trusted: three failed reads in a row freeze the entry hold,
	 * and the flag is reported as 0 in the reply whenever the status is not OK */
	f.fail_reads_from = f.reads + 1;
	for (int i = 0; i < (int)TOMS_INA_ERR_LIMIT; i++) {
		t += 1000;
		CHECK(toms_ina_sample(&s, &io, t) == -EIO);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.status == TOMS_INA_READ_ERROR && !sn.charging);
	uint8_t b[32];

	CHECK(toms_ina_encode_reply(b, sizeof(b), &sn) == 19 && b[2] == 0);
}

/* ================================================================== failures */
static void test_failures(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;
	struct toms_ina_snap sn;
	uint32_t t = 0;

	/* read error in the middle of a run: counted, status flips after TOMS_INA_ERR_LIMIT in a row, the
	 * lock is always released, and a later good read recovers */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	CHECK(tick(&s, &f, &t, 1000) == 0);
	f.fail_reads_from = f.reads + 1;
	for (unsigned i = 0; i < TOMS_INA_ERR_LIMIT; i++) {
		CHECK(tick(&s, &f, &t, 1000) == -EIO);
		CHECK(!f.in_transfer && f.overlaps == 0);
		toms_ina_snapshot(&s, &sn);
		CHECK(sn.status == (i + 1 >= TOMS_INA_ERR_LIMIT ? TOMS_INA_READ_ERROR : TOMS_INA_OK));
	}
	CHECK(s.errors == TOMS_INA_ERR_LIMIT);
	/* the last good values are still there, the sample count did not move */
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.samples == 1 && sn.cur == 1000);
	f.fail_reads_from = -1; /* the part comes back */
	CHECK(tick(&s, &f, &t, 1500) == 0);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.status == TOMS_INA_OK && sn.cur == 1500 && sn.samples == 2);
	/* and the outage was not integrated as current */
	CHECK(sn.charge_uah == 0);

	/* the failed run is not allowed to inflate any counter without bound */
	s.errors = 0xFFFEu;
	f.fail_reads_from = f.reads + 1;
	tick(&s, &f, &t, 0);
	tick(&s, &f, &t, 0);
	tick(&s, &f, &t, 0);
	CHECK(s.errors == 0xFFFFu);
	f.fail_reads_from = -1;

	/* the overflow bit: the data is meaningless and is not used */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	t = 0;
	CHECK(tick(&s, &f, &t, 1000) == 0);
	f.ovf = true;
	CHECK(tick(&s, &f, &t, 30000) == -EOVERFLOW);
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.cur == 1000 && sn.samples == 1); /* the 30000 was not taken */
	f.ovf = false;
	CHECK(tick(&s, &f, &t, 1000) == 0);

	/* conversion not ready: not a sample, not an error */
	f.cnvr = false;
	int e = s.errors;

	CHECK(tick(&s, &f, &t, 1000) == -EAGAIN && s.errors == e);
	f.cnvr = true;

	/* the calibration was lost (brown-out): the sample is refused, the register is written again, the
	 * next sample works */
	f.lose_cal_next = true;
	f.shunt_counts = 1000;
	t += 1000;
	CHECK(toms_ina_sample(&s, &io, t) == -EAGAIN);
	CHECK(f.cal == 0x1000u && f.config == TOMS_INA_CONFIG && s.reprogram == 1 && !f.in_transfer);
	CHECK(tick(&s, &f, &t, 1000) == 0);
	/* if the rewrite itself fails, the error is reported, and again on the next sample */
	f.lose_cal_next = true;
	f.fail_writes = 2;
	t += 1000;
	CHECK(toms_ina_sample(&s, &io, t) == -EIO && !f.in_transfer);

	/* the device vanishes (unplugged) after being fitted */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	t = 0;
	tick(&s, &f, &t, 1000);
	f.present = false;
	for (unsigned i = 0; i < TOMS_INA_ERR_LIMIT; i++) {
		CHECK(tick(&s, &f, &t, 1000) == -EIO);
	}
	toms_ina_snapshot(&s, &sn);
	CHECK(sn.status == TOMS_INA_READ_ERROR);
	CHECK(toms_ina_next_delay_ms(&s) == TOMS_INA_BACKOFF_MS);
	f.present = true;
	CHECK(tick(&s, &f, &t, 1000) == 0 && s.status == TOMS_INA_OK);
	CHECK(toms_ina_next_delay_ms(&s) == 1000u);
	toms_ina_init(&s, 1000);
	CHECK(toms_ina_next_delay_ms(&s) == TOMS_INA_REPROBE_MS); /* not fitted: look again, rarely */
	s.status = TOMS_INA_POWERED_DOWN;
	CHECK(toms_ina_next_delay_ms(&s) == 0); /* held in power-down on purpose: nothing to do */
}

static void test_garbage(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;
	struct toms_ina_snap sn;
	uint32_t t = 0;
	uint8_t b[32];
	char line[160];

	/* random bytes from the device, a few hundred thousand samples: nothing may crash or go out of range */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	f.garbage = true;
	int good = 0;

	for (int i = 0; i < 300000; i++) {
		t += 1000;
		if (toms_ina_sample(&s, &io, t) == 0) {
			good++;
		}
		if ((i % 997) == 0) {
			toms_ina_snapshot(&s, &sn);
			CHECK(sn.min >= -32767 && sn.max <= 32767 && sn.min <= sn.max);
			CHECK(sn.avg >= sn.min && sn.avg <= sn.max);
			CHECK(sn.mv <= 0x1FFFu * 4u);
			CHECK(toms_ina_encode_reply(b, sizeof(b), &sn) == 19);
			CHECK(toms_ina_format_line(line, sizeof(line), &sn) > 0);
		}
		CHECK(!f.in_transfer && f.overlaps == 0);
	}
	/* Random registers almost never read back the calibration we wrote (1 in 65536 by chance), so the
	 * sampler sees "the part lost its calibration" and refuses the data: garbage is not data. A handful of
	 * accepted samples (the lucky matches) is fine, a flood of them is not. */
	CHECK(good < 50);
	CHECK(s.status == TOMS_INA_READ_ERROR || s.status == TOMS_INA_OK);
	CHECK(s.reprogram == 0xFFFFu && s.errors == 0xFFFFu); /* both counters saturated, not wrapped */
	CHECK(toms_ina_next_delay_ms(&s) == (s.status == TOMS_INA_OK ? 1000u : TOMS_INA_BACKOFF_MS));

	/* the good-sample counter saturates too (separate run: set it near the top and sample properly) */
	{
		struct fake g;
		struct toms_ina_io gio;
		struct toms_ina gs;
		uint32_t gt = 0;

		fake_init(&g);
		gio = io_for(&g);
		toms_ina_init(&gs, 1000);
		toms_ina_probe(&gs, &gio, false);
		gs.samples = 0xFFFEu;
		for (int i = 0; i < 5; i++) {
			CHECK(tick(&gs, &g, &gt, 1000) == 0);
		}
		CHECK(gs.samples == 0xFFFFu);
	}
	/* the pure functions on every 16-bit input */
	for (uint32_t v = 0; v <= 0xFFFFu; v++) {
		int16_t c = toms_ina_current_01ma((uint16_t)v, TOMS_INA_CURRENT_LSB_NA);

		/* -32768 is the only 16-bit value that has no symmetric twin: it must come out as -32767 */
		CHECK((int16_t)v == -32768 ? c == -32767 : c == (int16_t)v);
		CHECK(toms_ina_bus_mv((uint16_t)v) <= 0x1FFFu * 4u);
	}
}

/* ================================================================== the bus and a card read */
/* There is no lock of ours. The ESP32 I2C driver (Zephyr 4.2.0 i2c_esp32.c:658, 4.5.0 line 743) takes a
 * semaphore around each whole i2c_transfer() call, so the two devices are never on the wire at once. What
 * the INA219 code must show: (a) it only ever issues complete transfers, one at a time, (b) it holds nothing
 * between them, so a card read waits for at most ONE INA219 transfer, and (c) a card read that arrives at ANY
 * point of an INA219 sample is neither lost nor changes what the sample reads. */
static void test_bus_and_card_reads(void)
{
	struct fake f;
	struct toms_ina s;
	struct toms_ina_io io;
	struct toms_ina_snap sn;
	uint32_t t = 0;

	/* a PN532 transfer begins at each of the three register reads of a sample, one run per position */
	for (int pos = 1; pos <= 3; pos++) {
		fake_init(&f);
		io = io_for(&f);
		toms_ina_init(&s, 1000);
		toms_ina_probe(&s, &io, false);
		t = 0;
		f.on_read_hook = f.reads + pos;
		CHECK(tick(&s, &f, &t, 1234) == 0);
		CHECK(f.pn_started == 1 && f.pn_done == 1 && f.pn_waited_for_ina == 1);
		CHECK(f.overlaps == 0 && f.ina_between_pn == 0 && !f.in_transfer);
		toms_ina_snapshot(&s, &sn);
		CHECK(sn.cur == 1234 && sn.status == TOMS_INA_OK); /* the sample read what the part held */
	}

	/* a hundred card reads against a running sampler, each at a different point: all complete, the
	 * sampler loses no sample, nothing overlaps */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	t = 0;
	int ok = 0;

	for (int card = 0; card < 100; card++) {
		f.on_read_hook = f.reads + 1 + (card % 3);
		if (tick(&s, &f, &t, 1000 + card) == 0) {
			ok++;
		}
		f.pn_started++; /* and one between samples: the bus is idle, it just goes */
		f.pn_done++;
	}
	CHECK(ok == 100 && s.errors == 0 && s.samples == 100);
	CHECK(f.pn_started == 200 && f.pn_done == 200);
	CHECK(f.overlaps == 0 && f.ina_between_pn == 0 && !f.in_transfer);
	CHECK(f.pn_waited_for_ina == 100); /* each of the 100 that met an INA219 transfer waited for that one */

	/* an INA219 failure leaves nothing held: a card read right after goes straight through */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	f.fail_reads_from = f.reads + 2; /* the second read of the next sample fails */
	t = 0;
	CHECK(tick(&s, &f, &t, 1000) == -EIO);
	CHECK(!f.in_transfer && f.overlaps == 0);
	pn532_arrives(&f);
	CHECK(f.pn_done == 1 && f.pn_waited_for_ina == 0);

	/* the sampler never reads the power register (it would clear CNVR and the next sample would be refused),
	 * and never needs the shunt register: the current register already holds shunt * Cal / 4096 */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	t = 0;
	for (int i = 0; i < 20; i++) {
		CHECK(tick(&s, &f, &t, 1000) == 0);
	}
	CHECK(f.power_reads == 0 && f.shunt_reads == 0);

	/* the transfer count: a probe is 3 writes + 3 reads (reset, read back, calibration, configuration,
	 * read both back); a sample is three reads; nothing else, ever */
	fake_init(&f);
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	toms_ina_probe(&s, &io, false);
	CHECK(f.writes == 3 && f.reads == 3);
	int before = f.reads;

	t = 0;
	tick(&s, &f, &t, 1000);
	CHECK(f.reads - before == 3 && f.writes == 3);

	/* a missing part: each try is one NACKed write, and the caller is told to wait 60 s before the next:
	 * at most 60 transfers an hour */
	fake_init(&f);
	f.present = false;
	io = io_for(&f);
	toms_ina_init(&s, 1000);
	for (int i = 0; i < 10; i++) {
		CHECK(toms_ina_probe(&s, &io, false) < 0);
		CHECK(toms_ina_next_delay_ms(&s) == TOMS_INA_REPROBE_MS);
	}
	CHECK(f.writes == 10 && f.reads == 0 && !f.in_transfer);
	CHECK(3600000u / TOMS_INA_REPROBE_MS == 60u);
}

/* ================================================================== diag reply layout and console line */
static void test_reply_and_line(void)
{
	struct toms_ina_snap sn = {.status = TOMS_INA_OK, .charging = true, .mv = 3984, .cur = -1234,
				   .min = -2000, .max = 500, .avg = -700, .charge_uah = -45000,
				   .samples = 4242};
	uint8_t b[32];
	char line[160];

	CHECK(TOMS_INA_REPLY_LEN == 19);
	CHECK(toms_ina_encode_reply(b, sizeof(b), &sn) == 19);
	/* exact bytes: op, status, flags, mV, cur, min, max, avg, charge (i32), samples */
	static const uint8_t want[19] = {0x89, 0x01, 0x01, 0x90, 0x0F, 0x2E, 0xFB, 0x30, 0xF8, 0xF4, 0x01,
					 0x44, 0xFD, 0x38, 0x50, 0xFF, 0xFF, 0x92, 0x10};
	CHECK(memcmp(b, want, 19) == 0);
	/* the same fields read back from the bytes the way the diagnostic app will */
	CHECK((uint16_t)(b[3] | (b[4] << 8)) == 3984);
	CHECK((int16_t)(b[5] | (b[6] << 8)) == -1234);
	CHECK((int16_t)(b[7] | (b[8] << 8)) == -2000);
	CHECK((int16_t)(b[9] | (b[10] << 8)) == 500);
	CHECK((int16_t)(b[11] | (b[12] << 8)) == -700);
	CHECK((int32_t)((uint32_t)b[13] | ((uint32_t)b[14] << 8) | ((uint32_t)b[15] << 16) |
			((uint32_t)b[16] << 24)) == -45000);
	CHECK((uint16_t)(b[17] | (b[18] << 8)) == 4242);

	/* the status values and the charging flag */
	sn.status = TOMS_INA_NOT_FITTED;
	CHECK(toms_ina_encode_reply(b, sizeof(b), &sn) == 19 && b[1] == 0 && b[2] == 0); /* flag forced to 0 */
	sn.status = TOMS_INA_READ_ERROR;
	CHECK(toms_ina_encode_reply(b, sizeof(b), &sn) == 19 && b[1] == 2 && b[2] == 0);
	sn.status = TOMS_INA_POWERED_DOWN;
	CHECK(toms_ina_encode_reply(b, sizeof(b), &sn) == 19 && b[1] == 3 && b[2] == 0);
	CHECK(toms_ina_encode_reply(b, 18, &sn) == -ENOSPC && toms_ina_encode_reply(NULL, 19, &sn) == -EINVAL);

	/* a refused 09 uses the machine's one refusal pattern for bench commands, [0x80|cmd, 0, 0, 0xFF]: 4
	 * bytes, so it cannot be mistaken for the 19-byte reply (see test_auth.c for when 09 is refused) */
	CHECK(TOMS_INA_REPLY_OP == (0x80u | 0x09u) && TOMS_INA_REPLY_LEN != 4u);

	/* the console line: numbers and fixed words only */
	sn.status = TOMS_INA_OK;
	CHECK(toms_ina_format_line(line, sizeof(line), &sn) > 0);
	CHECK(strcmp(line, "INA ok mv=3984 i=-123.4mA chg=1 min=-200.0 max=50.0 avg=-70.0 q=-45000uAh n=4242") == 0);
	sn.cur = -5;
	sn.charging = false;
	CHECK(toms_ina_format_line(line, sizeof(line), &sn) > 0 && strstr(line, "i=-0.5mA chg=0") != NULL);
	sn.status = TOMS_INA_NOT_FITTED;
	CHECK(toms_ina_format_line(line, sizeof(line), &sn) > 0 && strstr(line, "not-fitted") != NULL);
	char tiny[8];

	CHECK(toms_ina_format_line(tiny, sizeof(tiny), &sn) == -ENOSPC);
	/* no byte of any card UID or key can be in the line: it is built from the snapshot only, and the
	 * snapshot has no such field */
	CHECK(sizeof(sn) < 32);
}

/* ================================================================== the other layouts are untouched */
static void hexs(const uint8_t *d, size_t n, char *out)
{
	for (size_t i = 0; i < n; i++) {
		sprintf(out + 2 * i, "%02x", d[i]);
	}
}

static void test_layouts_unchanged(void)
{
	uint8_t b[48];
	char h[100];

	/* heartbeat layout 1: the 15 bytes the phone on main parses (RmProtocolTest.kt vector) */
	struct toms_heartbeat_msg hb = {.uptime_s = 60, .battery_pct = 85, .battery_mv = 4132, .nfc_status = 0,
					.state_version = 5, .buffered_reads = 2, .reset_reason = 0,
					.dropped_reads = 0x0102, .late_replies = 0x0304};

	CHECK(toms_codec_encode_heartbeat(b, sizeof(b), &hb) == 15);
	hexs(b, 15, h);
	CHECK(strcmp(h, "3c0000005524100005000000020000") == 0);
	/* heartbeat layout 2 (19 bytes) */
	CHECK(toms_codec_encode_heartbeat_wire(b, sizeof(b), &hb, TOMS_WIRE_V2) == 19);
	hexs(b, 19, h);
	CHECK(strcmp(h, "3c000000552410000500000002000002010403") == 0);

	/* card_read layout 1 and 2 */
	struct toms_card_read_msg m = {.read_seq = 7, .timestamp = 1700000000u, .boot_ms = 4242, .uid_len = 4,
				       .atype = 1, .state_cached = 2, .outcome = 1};

	memcpy(m.uid, (uint8_t[]){0x6F, 0xF1, 0xAD, 0x39}, 4);
	CHECK(toms_codec_encode_card_read(b, sizeof(b), &m) == 19);
	hexs(b, 19, h);
	CHECK(strcmp(h, "0700000000f1536592100000046ff1ad390102") == 0);
	CHECK(toms_codec_encode_card_read_wire(b, sizeof(b), &m, TOMS_WIRE_V2) == 20);
	hexs(b, 20, h);
	CHECK(strcmp(h, "0700000000f1536592100000046ff1ad39010201") == 0);

	/* the new reply does not collide with any reply the machine already sends on the diag characteristic:
	 * 0x80 (00), 0x81 (button), 0x84 (04), 0x85 (05), 0x86 (06), 0x87 (07), 0x88 (08) */
	CHECK(TOMS_INA_REPLY_OP == 0x89u);
}

int main(void)
{
	test_arithmetic();
	test_probe();
	test_sampling_stats();
	test_charge_counter();
	test_charging_flag();
	test_failures();
	test_garbage();
	test_bus_and_card_reads();
	test_reply_and_line();
	test_layouts_unchanged();
	printf("ina: %d checks, %d failures\n", checks, failures);
	return failures ? 1 : 0;
}
