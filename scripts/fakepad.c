/* Synthetic gamepad for testing the port's trigger-convention decision.
 *
 * Creates a uinput device with a chosen axis layout and button set, holds every axis
 * at its resting value - breathing by one unit, because a pad that is perfectly still
 * stops talking and an app that came later never learns where anything rests - and
 * optionally squeezes one axis after a delay. The point is to reproduce two real
 * pads' descriptors on a phone that owns neither:
 *
 *   --layout standard  the Android standard gamepad set (X Y Z RX RY RZ, hat, LT RT,
 *                    GAS BRAKE, plus the GENERIC pair a driver adds), with RZ signed
 *                    and resting at its minimum. Sorted, RZ lands on Godot axis 5 -
 *                    the position the game calls TRIGGER_RIGHT - so the Moon Interact
 *                    reads a trigger that rests at -1.
 *   --layout xbox    no RX or RY, named "Xbox Wireless Controller" so Godot picks the
 *                    built-in mapping entry whose `righttrigger:+a5` rescales 0..1
 *                    travel by 2v-1, and its right trigger resting at 23/255 = 0.09,
 *                    the residual a handheld's trigger was measured at in the field
 *                    traces that started this.
 *
 * Which raw code becomes which Android axis is not what the names suggest, and both
 * guesses were made here before being checked; see the note above TRIG_L below.
 * Android normalizes the stick axes and the hat to -1..1 and the triggers to 0..1, so
 * absinfo is written in device units and the port sees normalized ones.
 *
 * `--name` matters: the port keys its stored answer by the pad's name and Godot hashes
 * the name to choose a mapping, so a run that must start with no history takes a name
 * nobody has used.
 *
 * A squeeze is `--press AX:VALUE [--press-after S] [--release-after S]`: it starts S
 * seconds in (4 by default) and lets go release_after seconds later, or holds to the end
 * of the run when that is 0. `AX` is RZ, RT (ABS_BRAKE) or LT (ABS_GAS) - and which of
 * those the game's two trigger slots read is a property of the layout, not of the name:
 * `standard` puts RY/RZ in the sorted slots the game reads, `xbox` puts LT/RT there. Press
 * the axis `trigger map` named in the launch log or the run measures a resting pad.
 *
 * Build and push with scripts/build-fakepad.sh (the NDK's clang is what compiles this
 * for bionic - and the *newest* NDK: r26's static libc emits a TLS segment Android 16
 * refuses to load; on a Nix-only userland the driver needs the same glibc sandbox
 * the APK build uses). Run it as the adb shell user: on the LineageOS phone used
 * for this port /dev/uinput is
 * crw-rw---- uhid:uhid and shell is a member of uhid, so no root is needed.
 *   adb shell 'nohup /data/local/tmp/fakepad --layout standard --hold 60 >/dev/null 2>&1 &'
 * Start the pad before launching the game, and keep the game the focused window: a
 * paused activity does not tick, which from the log looks exactly like a patch that
 * was never installed.
 */
#include <linux/input.h>
#include <linux/uinput.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>

/* Android's axis numbers come from Linux codes through its own table, and not the
 * table its names suggest. `dumpsys input` on the device, with the raw codes from
 * `getevent -li` alongside the MotionRange names, says that on this kernel the
 * axes the game reads as triggers are mirrored from ABS_GAS and ABS_BRAKE, while
 * ABS_HAT2X and ABS_HAT2Y - which is where a joystick driver would put a pair of
 * analog triggers - arrive as AXIS_GENERIC_1 and AXIS_GENERIC_2, which the engine
 * lists but the game never reads. ABS_HAT0X/0Y become the hat axes the engine drops.
 * So the residual a real pad's right trigger sits at has to be driven on ABS_BRAKE
 * here; a harness that writes it on ABS_HAT2Y holds the game's trigger at 0 and
 * measures nothing, which is exactly what an earlier revision of this file did. */
#ifndef ABS_HAT0X
#define ABS_HAT0X 0x10
#endif
#ifndef ABS_HAT0Y
#define ABS_HAT0Y 0x11
#endif
#ifndef ABS_HAT2X
#define ABS_HAT2X 0x14
#endif
#ifndef ABS_HAT2Y
#define ABS_HAT2Y 0x15
#endif
#ifndef ABS_GAS
#define ABS_GAS 0x09
#endif
#ifndef ABS_BRAKE
#define ABS_BRAKE 0x0a
#endif

/* Android AXIS_LTRIGGER / AXIS_RTRIGGER. */
#define TRIG_L ABS_GAS
#define TRIG_R ABS_BRAKE

static int fd = -1;

static void enable_bit(int type, int code) {
	if (ioctl(fd, UI_SET_EVBIT, type) < 0) { perror("UI_SET_EVBIT"); exit(1); }
	int req = type == EV_ABS ? UI_SET_ABSBIT : type == EV_KEY ? UI_SET_KEYBIT : UI_SET_MSCBIT;
	if (code >= 0 && ioctl(fd, req, code) < 0) { perror("UI_SET_BIT"); exit(1); }
}

static void emit(int type, int code, int value) {
	struct input_event ev;
	memset(&ev, 0, sizeof(ev));
	ev.type = (short)type;
	ev.code = (short)code;
	ev.value = value;
	if (write(fd, &ev, sizeof(ev)) != (ssize_t)sizeof(ev)) {
		perror("write event"); exit(1);
	}
}

static void syn(void) { emit(EV_SYN, SYN_REPORT, 0); }

/* Range for one absolute axis. The kernel takes these from the
 * `uinput_user_dev` record written before UI_DEV_CREATE - one array per field -
 * and Android turns that record into the MotionRange the port reads, so minimum
 * and maximum here are what decides whether a signed trigger looks like one. */
static struct uinput_user_dev udev;
static int udev_axes;

static void set_abs(int code, int mn, int mx, int flat, int fuzz) {
	udev.absmin[code] = mn;
	udev.absmax[code] = mx;
	udev.absflat[code] = flat;
	udev.absfuzz[code] = fuzz;
	enable_bit(EV_ABS, code);
	udev_axes++;
}

int main(int argc, char **argv) {
	const char *layout = "standard";
	const char *name = "MMono Test Pad";
	int press_axis = -1, press_value = 0, press_after = 4, hold = 12;
	int lt_raw = 0, rt_raw = 0, release_after = 0, trigs_set = 0;
	int named = 0;
	for (int i = 1; i < argc; i++) {
		if (i + 1 >= argc) { fprintf(stderr, "%s needs a value\n", argv[i]); return 2; }
		if (!strcmp(argv[i], "--layout")) layout = argv[++i];
		else if (!strcmp(argv[i], "--trigs")) {
			/* --trigs LT:23,RT:0 - the raw 0..255 value each analog trigger is held
			 * at. Which one carries a handheld's residual decides which slot of the
			 * game's two the fault lands on, and the two are not interchangeable:
			 * a rest that the engine's mapping turns into -0.82 is a held control
			 * where a rest of exactly 0 is a clean one. */
			char buf[64];
			snprintf(buf, sizeof(buf), "%s", argv[++i]);
			trigs_set = 1;
			for (char *tok = strtok(buf, ","); tok; tok = strtok(NULL, ",")) {
				char *colon = strchr(tok, ':');
				if (!colon) continue;
				int v = atoi(colon + 1);
				if (!strncmp(tok, "LT", 2)) lt_raw = v;
				else if (!strncmp(tok, "RT", 2)) rt_raw = v;
			}
		} else if (!strcmp(argv[i], "--release-after")) { release_after = atoi(argv[++i]); }
		else if (!strcmp(argv[i], "--press-after")) { press_after = atoi(argv[++i]); }
		else if (!strcmp(argv[i], "--press")) {
			/* --press RZ:-127 style: axis and the value to send after the delay */
			press_axis = !strncmp(argv[i + 1], "RZ", 2) ? ABS_RZ
				: !strncmp(argv[i + 1], "RT", 2) ? TRIG_R
				: !strncmp(argv[i + 1], "LT", 2) ? TRIG_L : ABS_X;
			const char *c = strchr(argv[i + 1], ':');
			press_value = c ? atoi(c + 1) : 0;
			i++;
		} else if (!strcmp(argv[i], "--hold")) { hold = atoi(argv[++i]); }
		else if (!strcmp(argv[i], "--name")) { name = argv[++i]; named = 1; }
	}
	int xbox = !strcmp(layout, "xbox");
	/* The name is what the port keys its stored answer by, and what Godot hashes to
	 * choose a controller mapping, so a run that must start from nothing - no
	 * convention decided on an earlier launch, no mapping matched - takes a name
	 * nobody has used. `--layout xbox` brings its real name along unless overridden,
	 * because the name is half of what that layout is testing. */
	if (xbox && !named) name = "Xbox Wireless Controller";

	fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
	if (fd < 0) { perror("open /dev/uinput"); return 1; }

	enable_bit(EV_KEY, BTN_JOYSTICK);
	int keys[] = { BTN_A, BTN_B, BTN_X, BTN_Y, BTN_TL, BTN_TR, BTN_SELECT,
	               BTN_START, BTN_MODE, BTN_THUMBL, BTN_THUMBR };
	for (unsigned i = 0; i < sizeof(keys) / sizeof(keys[0]); i++) enable_bit(EV_KEY, keys[i]);
	enable_bit(EV_MSC, MSC_SCAN);

	memset(&udev, 0, sizeof(udev));
	udev.id.bustype = BUS_USB;
	udev.id.vendor = 0x1234;
	udev.id.product = xbox ? 0x0ea0 : 0x0b00;
	udev.id.version = 1;
	snprintf(udev.name, sizeof(udev.name), "%s", name);

	/* Resting values per layout: signed axes rest at their minimum when the
	 * layout says that axis is a trigger, at 0 when it is a stick. */
	int rz_rest = xbox ? 0 : -127;
	int rt_rest = xbox ? 23 : 0;   /* 23/255 = 0.09, the measured handheld residual */
	int lt_rest = 0;
	if (trigs_set) { lt_rest = lt_raw; rt_rest = rt_raw; }
	set_abs(ABS_X, -127, 127, 9, 0);
	set_abs(ABS_Y, -127, 127, 9, 0);
	set_abs(ABS_Z, -127, 127, 9, 0);
	if (!xbox) {
		set_abs(ABS_RX, -127, 127, 9, 0);
		set_abs(ABS_RY, -127, 127, 9, 0);
	}
	set_abs(ABS_RZ, -127, 127, 9, 0);
	set_abs(ABS_HAT0X, -1, 1, 0, 0);
	set_abs(ABS_HAT0Y, -1, 1, 0, 0);
	set_abs(TRIG_L, 0, 255, 0, 0);   /* ABS_GAS -> Android AXIS_LTRIGGER */
	set_abs(TRIG_R, 0, 255, 0, 0);   /* ABS_BRAKE -> Android AXIS_RTRIGGER */
	/* The analog pair a joystick driver would use for triggers, which Android
	 * surfaces as AXIS_GENERIC_1/2: in the list the engine sorts, out of the two
	 * slots the game reads. Real pads carry these, so the harness does too. */
	set_abs(ABS_HAT2X, 0, 255, 0, 0);
	set_abs(ABS_HAT2Y, 0, 255, 0, 0);

	if (write(fd, &udev, sizeof(udev)) != (ssize_t)sizeof(udev)) {
		perror("write uinput_user_dev"); return 1;
	}
	if (ioctl(fd, UI_DEV_CREATE) < 0) { perror("UI_DEV_CREATE"); return 1; }
	printf("created %s (%s, %d axes)\n", udev.name, layout, udev_axes);

	/* Four reports a second, each one a unit off the last on the axes that hold a
	 * non-zero rest. The kernel drops an absolute event whose value repeats, so a
	 * pad that is perfectly still stops talking - and an app that came after it
	 * never learns where its axes rest, which leaves the engine holding the 0.0 it
	 * starts every axis at instead of the -1 a signed stick really sits at. Real
	 * potentiometers breathe by a few counts; the port's own settle window treats
	 * that as rest, so this is the quiet a real pad keeps, not a trick. */
	for (int t = 0; t < hold * 4; t++) {
		int dither = (t & 1) ? 1 : 0;
		int rz = rz_rest < 127 ? rz_rest + dither : rz_rest - dither;
		int lt = lt_rest < 255 ? lt_rest + dither : lt_rest - dither;
		int rt = rt_rest < 255 ? rt_rest + dither : rt_rest - dither;
		/* A squeeze that ends: `--press RT:255 --release-after 2` holds the trigger
		 * down from press_after seconds for release_after seconds and then lets it go
		 * back to its rest. Pressing is not the fault to reproduce - the fault is the
		 * release that follows a press, which is where a held Moon Interact comes from
		 * on a pad whose value the engine rescales. */
		int pressed = press_axis >= 0 && t >= press_after * 4
			&& (release_after <= 0 || t < (press_after + release_after) * 4);
		if (press_axis == ABS_RZ && pressed) rz = press_value;
		if (press_axis == TRIG_R && pressed) rt = press_value;
		if (press_axis == TRIG_L && pressed) lt = press_value;
		emit(EV_ABS, ABS_X, 0);
		emit(EV_ABS, ABS_Y, 0);
		emit(EV_ABS, ABS_Z, 0);
		if (!xbox) { emit(EV_ABS, ABS_RX, 0); emit(EV_ABS, ABS_RY, 0); }
		emit(EV_ABS, ABS_RZ, rz);
		emit(EV_ABS, ABS_HAT0X, 0);
		emit(EV_ABS, ABS_HAT0Y, 0);
		emit(EV_ABS, TRIG_L, lt);
		emit(EV_ABS, TRIG_R, rt);
		emit(EV_ABS, ABS_HAT2X, 0);
		emit(EV_ABS, ABS_HAT2Y, 0);
		syn();
		usleep(250000);
	}
	ioctl(fd, UI_DEV_DESTROY);
	close(fd);
	return 0;
}
