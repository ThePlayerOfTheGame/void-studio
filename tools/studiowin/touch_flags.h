#ifndef STUDIO_DROID_TOUCH_FLAGS_H
#define STUDIO_DROID_TOUCH_FLAGS_H

#include <string.h>

/* WH_GETMESSAGE also observes PM_NOREMOVE peeks. They are not another press or
 * release and must not advance contact/button state. */
static int studio_touch_consumed(int code, unsigned removed)
{
    return code >= 0 && removed == 1; /* PM_REMOVE */
}

static int studio_touch_mouse_mode(const char *text)
{
    if (strstr(text, "mouse=off")) return 0;
    if (strstr(text, "mouse=global")) return 2;
    if (strstr(text, "mouse=sync")) return 3;
    return 1;
}

/* Wine 11's X11 touch driver sends INCONTACT even on POINTERUP and the
 * following POINTERLEAVE. Roblox can interpret that as another held finger.
 * Only normalize release messages; leave IDs, coordinates, down and moves alone. */
static unsigned studio_touch_flags(unsigned message, unsigned flags)
{
    if (message == 0x0247 || message == 0x024a) /* WM_POINTERUP / WM_POINTERLEAVE */
        flags &= ~(0x0004u | 0x0010u);          /* INCONTACT / FIRSTBUTTON */
    return flags;
}

/* Wine reports one touch's compatibility mouse button more than once, and not always to the same
 * window: the promoted pointer path and the X core path each press, while the releases do not
 * pair up the same way. A button that never gets its release leaves its window owning the pointer
 * capture, so Studio's thumbstick keeps input and camera drags stop rotating.
 *
 * The pairing is per window: balancing the totals across the process makes it worse, because one
 * window then receives a release it never pressed and loses the press it did deliver. So each
 * window keeps one outstanding press of its own.
 *
 * mode 0 delivers everything (Wine's own behaviour), mode 1 pairs per window, mode 2 pairs over
 * the whole process. A press still down after STUDIO_MOUSE_STALE_MS means its release was lost
 * (window destroyed mid-press, capture cancelled), so the next press resynchronizes. */
#define STUDIO_MOUSE_STALE_MS 1500u
#define STUDIO_MOUSE_WINDOWS 8

struct studio_mouse_window {
    unsigned long long window;
    unsigned long pressed;
    int down;
    unsigned presses, duplicates, releases, strays;
};

static struct studio_mouse_window studio_mouse_windows[STUDIO_MOUSE_WINDOWS];
static int studio_mouse_down;
static unsigned long studio_mouse_pressed;

/* Mode 3: Roblox ends one contact per release but starts one per press, and Wine reports two
 * presses for a touch, so a contact is left behind on every gesture. Rather than dropping a press
 * (which stops the touch being recognised at all), report how many releases to re-post so the
 * presses and releases balance. Returns that count for the caller to post. */
#define STUDIO_MOUSE_SYNC_WINDOWS 8
struct studio_mouse_sync_slot { unsigned long long window; unsigned presses; unsigned long last; };
static struct studio_mouse_sync_slot studio_mouse_sync[STUDIO_MOUSE_SYNC_WINDOWS];

static int studio_mouse_release_debt(unsigned long long window, unsigned message, unsigned long now)
{
    struct studio_mouse_sync_slot *slot = 0;
    if (message == 0x0201 || message == 0x0203) {
        for (unsigned i = 0; i < STUDIO_MOUSE_SYNC_WINDOWS && !slot; i++)
            if (studio_mouse_sync[i].window == window) slot = &studio_mouse_sync[i];
        if (!slot)
            for (unsigned i = 0; i < STUDIO_MOUSE_SYNC_WINDOWS && !slot; i++)
                if (!studio_mouse_sync[i].window || now - studio_mouse_sync[i].last > STUDIO_MOUSE_STALE_MS)
                    slot = &studio_mouse_sync[i];
        if (!slot) return 0;
        if (slot->window != window || now - slot->last > STUDIO_MOUSE_STALE_MS) slot->presses = 0;
        slot->window = window;
        slot->presses++;
        slot->last = now;
        return 0;
    }
    if (message != 0x0202) return 0;
    for (unsigned i = 0; i < STUDIO_MOUSE_SYNC_WINDOWS; i++)
        if (studio_mouse_sync[i].window == window) slot = &studio_mouse_sync[i];
    if (!slot || now - slot->last > STUDIO_MOUSE_STALE_MS) {
        if (slot) slot->presses = 0;
        return 0;
    }
    if (slot->presses) slot->presses--;
    int debt = (int)slot->presses;
    slot->presses = 0;
    slot->last = now;
    return debt;
}

static struct studio_mouse_window *studio_mouse_slot(unsigned long long window, unsigned long now)
{
    struct studio_mouse_window *recycle = &studio_mouse_windows[0];
    for (unsigned i = 0; i < STUDIO_MOUSE_WINDOWS; i++) {
        if (studio_mouse_windows[i].window == window)
            return &studio_mouse_windows[i];
    }
    for (unsigned i = 0; i < STUDIO_MOUSE_WINDOWS; i++) {
        struct studio_mouse_window *slot = &studio_mouse_windows[i];
        if (!slot->window) {
            slot->window = window;
            slot->down = 0;
            slot->pressed = now;
            slot->presses = slot->duplicates = slot->releases = slot->strays = 0;
            return slot;
        }
    }
    /* All taken: forget the window that has been quiet longest, preferring one that is not down. */
    for (unsigned i = 1; i < STUDIO_MOUSE_WINDOWS; i++) {
        struct studio_mouse_window *slot = &studio_mouse_windows[i];
        int better = slot->down != recycle->down ? !slot->down
                                                 : (long)(slot->pressed - recycle->pressed) < 0;
        if (better)
            recycle = slot;
    }
    recycle->window = window;
    recycle->down = 0;
    recycle->pressed = now;
    recycle->presses = recycle->duplicates = recycle->releases = recycle->strays = 0;
    return recycle;
}

/* Returns nonzero when the message is a second press or a release with no press. */
static int studio_mouse_duplicate(int mode, unsigned long long window, unsigned message, unsigned long now)
{
    struct studio_mouse_window *slot;
    if (message != 0x0201 && message != 0x0202 && message != 0x0203 && message != 0x001f)
        return 0;
    if (mode == 0)
        return 0;
    if (mode == 2) {
        switch (message) {
        case 0x0201: /* WM_LBUTTONDOWN */
        case 0x0203: /* WM_LBUTTONDBLCLK, what Wine calls a second press inside the double-click time */
            if (studio_mouse_down && now - studio_mouse_pressed < STUDIO_MOUSE_STALE_MS)
                return 1;
            studio_mouse_down = 1;
            studio_mouse_pressed = now;
            return 0;
        case 0x0202: /* WM_LBUTTONUP */
            if (!studio_mouse_down)
                return 1;
            studio_mouse_down = 0;
            return 0;
        default: /* WM_CANCELMODE: the system drops the capture, so drop our record too */
            studio_mouse_down = 0;
            return 0;
        }
    }

    slot = studio_mouse_slot(window, now);
    switch (message) {
    case 0x0201: /* WM_LBUTTONDOWN */
    case 0x0203: /* WM_LBUTTONDBLCLK */
        if (slot->down && now - slot->pressed < STUDIO_MOUSE_STALE_MS) {
            slot->duplicates++;
            return 1;
        }
        slot->down = 1;
        slot->pressed = now;
        slot->presses++;
        return 0;
    case 0x0202: /* WM_LBUTTONUP */
        if (!slot->down) {
            slot->strays++;
            return 1;
        }
        slot->down = 0;
        slot->releases++;
        return 0;
    default: /* WM_CANCELMODE */
        slot->down = 0;
        return 0;
    }
}

#endif
