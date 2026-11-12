/*
 * studiomenu.dll: Roblox Studio's Qt menus for the app's native menus (the Plugins bar, and the menus
 * plugins show with PluginMenu:ShowAsync). Loaded into Studio by studiomultitouch-load.exe; Studio's own
 * menu stays out of sight behind the app, which shows the same items and answers with a click on the item
 * Studio drew (so Studio sees an ordinary click on its own menu).
 *
 * One request per connection on 127.0.0.1:8793 (loopback only), a line answered with one JSON line:
 *   read      the open popup menus, topmost first: {"menus":[{"hwnd":N,"rect":[x,y,w,h],"items":[...]}],
 *             "cursor":[x,y]} (cursor: where a context menu opens, QCursor::pos for PluginMenu:ShowAsync)
 *   menubar   the main window's menu bar: {"items":[...]} (File, Edit, View, Plugins, ...)
 *   click HWND X Y         a left click at screen point X,Y of that menu window (mouse messages posted to it,
 *                          so it works wherever the window is)
 *   clickmenubar NAME      a click on that menu bar item (opens its menu)
 *   focus                  the widget with keyboard focus: {"rect":[x,y,w,h],"role":N,"parents":[[x,y,w,h],...]}
 *                          (Studio's script editor when a script is open: the app shows that area)
 *   dialog W H [XID]       the Studio dialog of about that size (or the one whose X window is XID):
 *                          {"title":..,"rect":..,"client":[x,y,w,h],"text":[..],
 *                          "buttons":[{"name","rect","enabled"}],"checks":[..+"on"]}
 *                          (client: the part Studio draws, without Wine's title bar and frame)
 *   idle 0|1               1: Qt is told the application is inactive, as when Studio's window loses the focus,
 *                          which starts Studio's own render throttle (RBX::Studio::RenderThrottler); 0: active
 *                          again. The app sends 1 when nobody has touched the screen for a while. {"ok":b}
 *   popupat X Y            whether screen point X,Y is on one of Studio's popups other than a menu (the script
 *                          editor's autocomplete): {"popup":true|false}
 *   find TITLE             a plugin's panel, by its title (docked or floating): {"rect":[x,y,w,h],"floating":b}
 *                          or {"rect":null}
 *   float W H TITLE        floats the panel (dragged off by its title bar) and sizes it W x H at the screen's top
 *                          right; answers as find
 *   dock TITLE             docks a floating panel back at the right of the viewport; answers as find
 *   docpanels              Studio's document panels (the place and the open scripts):
 *                          {"panels":[{"caption":..,"active":b,"focus":b,"rect":[x,y,w,h]}]}
 *   floatscript X Y W H    the script editor's document panel in a window of its own at that screen rectangle,
 *                          made Studio's script dock group (scripts opened later join it as tabs): {"ok":b}
 *   dockscript             the floated script back among the documents of the main window: {"ok":b}
 *   placescript X Y W H | hidescript | showscript    the script window moved, hidden or shown: {"ok":b}
 *   scriptwindow           the script window: {"rect":[x,y,w,h],"visible":b} or {"rect":null}
 *   scripteditor           the script shown in it, the area the app shows: {"rect":[x,y,w,h],"caption":..}
 *   showplace CAPTION      the place's document (that caption) made active (the script window hidden if over it)
 *   popups                 Studio's popups up other than menus: {"popups":[[x,y,w,h],...],"texttaps":N}
 *                          (texttaps: clicks in a popup that left the focus in a text field, so far)
 *   menupress MENU|NAME    that menu bar item pressed without its menu opening (alternatives: NAME|NAME2)
 *   hide 0|1               mobile mode: menus move off screen as soon as Studio shows them (the app shows
 *                          them), so Studio's own never appears over the 3D view; 0 in desktop mode
 * Items: {"name":..,"rect":[x,y,w,h],"enabled":b[,"checked":b][,"submenu":true][,"icon":KEY]} or
 * {"separator":true,...}. KEY names the item's icon, saved once as a 64-pixel PNG in Z:\tmp\studio-droid-icons
 * (the app's tmp directory), KEY.png (Qt's cache key of the icon, so a changed icon gets a new file).
 * Rectangles are the X screen's pixels.
 *
 * The items are read through Qt's accessibility interface (QAccessibleInterface), called directly on
 * Studio's UI thread. UI Automation reads the same tree but, under Wine, took about a second per element,
 * from inside Studio as much as from outside (30-50 s for the Plugins menu).
 * Qt is used only through functions Qt5Core/Qt5Gui/Qt5Widgets export, and virtual calls on the interface
 * Qt returns (Qt 5.15's QAccessibleInterface layout); nothing in Studio is patched or hooked except one
 * WH_GETMESSAGE hook on the UI thread, which runs a queued request there, and a WH_CALLWNDPROCRET hook that
 * moves a menu off screen when Studio shows it (mobile mode only).
 *
 * Build: tools/studiowin/build.sh
 */
#define _WIN32_WINNT 0x0A00
#include <winsock2.h>
#include <windows.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

/* Qt's exports (MSVC names). */
typedef void *(*FindFn)(uintptr_t);                 /* QWidget::find(WId) */
typedef void *(*QueryFn)(void *);                   /* QAccessible::queryAccessibleInterface(QObject *) */
typedef const unsigned short *(*Utf16Fn)(const void *); /* QString::utf16() const */
typedef void (*StringDtorFn)(void *);               /* QString::~QString() */
typedef void *(*FocusFn)(void);                     /* QApplication::focusWidget() */
typedef void *(*ParentFn)(const void *);            /* QWidget::parentWidget() const */
static FocusFn qt_focus;
static ParentFn qt_parent;
/* QGuiApplicationPrivate::setApplicationState(Qt::ApplicationState, bool forcePropagate): what Qt's Windows
   plugin calls when the application gains or loses the focus. */
typedef void (*AppStateFn)(int, char);
static AppStateFn qt_set_app_state;
#define QT_APP_INACTIVE 2
#define QT_APP_ACTIVE 4
static FindFn qt_find;
static QueryFn qt_query;
static Utf16Fn qt_utf16;
static StringDtorFn qt_string_dtor;

/* Icons (the Plugins bar shows each button's icon, as Studio's Plugins tab does). Classes returned by value
 * come back through a hidden pointer: after this for members, first for static functions. */
typedef void *(*ObjectFn)(void *);                            /* QAccessibleInterface::object() */
typedef void *(*ActionIconFn)(const void *, void *);          /* QAction::icon() const */
typedef char (*IconNullFn)(const void *);                     /* QIcon::isNull() const */
typedef long long (*IconKeyFn)(const void *);                 /* QIcon::cacheKey() const */
typedef void *(*IconPixmapFn)(const void *, void *, int, int, int, int); /* QIcon::pixmap(w, h, Mode, State) */
typedef char (*PixmapSaveFn)(const void *, const void *, const char *, int); /* QPixmap::save(QString, fmt, q) */
typedef void *(*FromUtf8Fn)(void *, const char *, int);       /* QString::fromUtf8(const char *, int) */
typedef void (*DtorFn)(void *);
static ActionIconFn qt_action_icon;
/* A menu's actions read without opening it (the Plugins bar): QWidget::actions(), QAction's text, state, submenu,
   and QAction::trigger() to press one. Opened, each of Studio's menus showed for a moment (one per plugin). */
typedef void *(*ActionsFn)(const void *, void *);        /* QWidget::actions() const -> QList<QAction *> */
typedef void *(*ActionTextFn)(const void *, void *);     /* QAction::text() const -> QString */
typedef char (*ActionBoolFn)(const void *);              /* QAction::isSeparator/isEnabled/isCheckable/isChecked */
typedef void *(*ActionMenuFn)(const void *);             /* QAction::menu() const */
typedef void (*ActionTriggerFn)(void *);                 /* QAction::trigger() */
static ActionsFn qt_widget_actions;
static ActionTextFn qt_action_text;
static ActionBoolFn qt_action_separator, qt_action_enabled, qt_action_checkable, qt_action_checked, qt_action_visible;
static ActionMenuFn qt_action_menu;
static ActionTriggerFn qt_action_trigger;
/* QMenu::aboutToShow(), the signal: Studio fills its Plugins menu (and each toolbar's) only from it, when the menu
   opens. Emitted here, the menu is filled without being shown. */
typedef void (*MenuSignalFn)(void *);
static MenuSignalFn qt_menu_about_to_show;
/* QMenu::popup(const QPoint &, QAction *): a toolbar's menu shown for a moment right of any X screen, where nothing
   is drawn: Studio gives the plugins' buttons their icons only in a menu that is shown. */
typedef void (*MenuPopupFn)(void *, const int *, void *);
static MenuPopupFn qt_menu_popup;
static IconNullFn qt_icon_null;
static IconKeyFn qt_icon_key;
static IconPixmapFn qt_icon_pixmap;
static PixmapSaveFn qt_pixmap_save;
static FromUtf8Fn qt_from_utf8;
static DtorFn qt_icon_dtor, qt_pixmap_dtor;
#define ICON_DIR "Z:\\tmp\\studio-droid-icons"

/*
 * Document panels (QtitanDocking.dll, which Studio imports: its exports were read with REA). A script open in
 * Studio is a DockDocumentPanel in the main window's document area; DockPanelManager::addDockWindow puts a
 * panel in a floating window of its own at a given rectangle, what dragging the tab out of the strip does.
 * Studio's own "script dock group" (setScriptDockGroupFromPanel) is where it opens later scripts.
 */
typedef void *(*PanelWidgetFn)(const void *);                 /* DockWidgetPanel::widget() const */
typedef const void *(*PanelCaptionFn)(const void *);          /* DockWidgetPanel::caption() const (QString &) */
typedef char (*PanelActiveFn)(const void *);                  /* DockWidgetPanel::isActive() const */
typedef void *(*PanelManagerFn)(const void *);                /* DockPanelBase::dockManager() const */
typedef void *(*AddDockWindowFn)(void *, void *, const int *); /* DockPanelManager::addDockWindow(panel, QRect &) */
typedef void (*ScriptGroupFn)(void *, void *, char);          /* DockPanelManager::setScriptDockGroupFromPanel */
typedef void (*InsertDocumentFn)(void *, void *);             /* DockPanelManager::insertDocumentPanel(panel) */
typedef void (*FindChildrenFn)(const void *, const void *, const void *, void *, int); /* qt_qFindChildren_helper */
static PanelWidgetFn qtn_widget;
static PanelCaptionFn qtn_caption;
static PanelActiveFn qtn_active;
static PanelManagerFn qtn_manager;
static AddDockWindowFn qtn_add_window;
static ScriptGroupFn qtn_script_group;
static InsertDocumentFn qtn_insert_document;
static FindChildrenFn qt_find_children;
typedef void *(*PanelListFn)(const void *, void *);           /* DockPanelManager::documentPanelList() const */
static PanelListFn qtn_panel_list;
typedef void *(*TopWindowFn)(const void *);                   /* DockPanelBase::topDockWindow() const */
typedef void (*SetGeometryFn)(void *, const int *);           /* QWidget::setGeometry(const QRect &) */
typedef void (*WidgetVoidFn)(void *);                         /* QWidget::show() / hide() / raise() */
static TopWindowFn qtn_top_window;
static SetGeometryFn qt_set_geometry;
/* A plugin panel's own title bar made tall enough to drag with a finger ("tool bar"): Qtitan's DockTitleBar takes
   its height from its font (Builder Sans at FIntDockPanelsFontSize, read once when the bar is made), so the bar's
   font is made larger and the bar given a minimum height. */
typedef void *(*TitleBarFn)(const void *);                     /* DockWidgetPanel::titleBar() const */
typedef int *(*AreasFn)(const void *, int *);                  /* DockWidgetPanel::allowedAreas() const (QFlags) */
typedef void (*SetAreasFn)(void *, int);                       /* DockWidgetPanel::setAllowedAreas(QFlags) */
typedef void (*SetIntFn)(void *, int);                         /* QWidget::setMinimumHeight, QFont::setPixelSize */
typedef const void *(*FontOfFn)(const void *);                 /* QWidget::font() const */
typedef void (*FontCopyFn)(void *, const void *);              /* QFont::QFont(const QFont &) */
typedef double (*FontPointsFn)(const void *);                  /* QFont::pointSizeF() const */
typedef int (*FontPixelsFn)(const void *);                     /* QFont::pixelSize() const */
typedef void (*FontSetPointsFn)(void *, double);               /* QFont::setPointSizeF(qreal) */
typedef void (*SetFontFn)(void *, const void *);               /* QWidget::setFont(const QFont &) */
static TitleBarFn qtn_title_bar;
static void (*qtn_set_allow_docking)(void *, char);   /* DockPanelManager::setAllowDocking(bool) */
static void (*qtn_set_full_drag)(void *, char);       /* DockPanelManager::setDockPanelFullContentsWhileDraggingShown */
static AreasFn qtn_allowed_areas;
static SetAreasFn qtn_set_allowed_areas;
static SetIntFn qt_set_min_height, qt_font_set_pixels;
static FontOfFn qt_font_of;
static FontCopyFn qt_font_copy;
static FontPointsFn qt_font_points;
static FontPixelsFn qt_font_pixels;
static FontSetPointsFn qt_font_set_points;
static SetFontFn qt_set_font;
static void (*qt_font_dtor)(void *);
static void *(*qt_widget_layout)(const void *);   /* QWidget::layout() const */
static void (*qt_add_strut)(void *, int);          /* QBoxLayout::addStrut(int) */
static char (*qt_layout_activate)(void *);         /* QLayout::activate() */
static const void *qt_button_meta;                 /* QAbstractButton::staticMetaObject */
static void (*qt_set_fixed_size)(void *, int, int); /* QWidget::setFixedSize(int, int) */
static void (*qt_set_icon_size)(void *, const int *); /* QAbstractButton::setIconSize(const QSize &) */
/* Each bar made larger once (its font scaled from its own), and the panel's docking areas before "tool bar" took
   them away (given back by "tool dock"). */
static void *tall_bars[16];
static void *undockable[16];
static int undockable_areas[16];
static WidgetVoidFn qt_show, qt_hide, qt_raise, qt_activate_window, qt_set_focus;
typedef void (*PanelVoidFn)(void *);                          /* DockWidgetPanel::activate() */
typedef uintptr_t (*WinIdFn)(const void *);                   /* QWidget::winId() const */
static PanelVoidFn qtn_activate;
static WinIdFn qt_win_id;
typedef void *(*WindowOfFn)(const void *);                    /* QWidget::window() const */
static WindowOfFn qt_window_of;
/* Experiments (qd OP NAME ...): the docking calls Studio's exports offer, one panel by caption. */
typedef void (*SetFloatFn)(void *, char);                     /* DockWidgetPanel::setFloat(bool) */
typedef void (*ManagerVoidFn)(void *);                        /* DockPanelManager::reacquireScriptDockGroup() */
typedef char (*ManagerPanelBoolFn)(void *, void *);           /* insertScriptDocumentIntoDockGroup(panel) */
typedef char (*InsertCentralFn)(void *, void *, int);         /* insertDocumentPanelIntoCentralPanel(panel, int) */
static SetFloatFn qtn_set_float;
static ManagerVoidFn qtn_reacquire;
static ManagerPanelBoolFn qtn_insert_group;
static InsertCentralFn qtn_insert_central;
static const void *qtn_manager_meta;
static const void *qtn_document_meta, *qt_list_null, *qt_object_meta;
typedef const char *(*ClassNameFn)(const void *);             /* QMetaObject::className() const */
static ClassNameFn qt_class_name;

/* QAccessibleInterface's virtual functions (Qt 5.15, MSVC x64: the destructor is slot 0). Members that
 * return a class return it through a hidden pointer passed after this. */
enum { V_OBJECT = 2, V_CHILD = 8, V_CHILDCOUNT = 9, V_TEXT = 11, V_RECT = 13, V_ROLE = 14, V_STATE = 15 };
typedef void *(*ChildFn)(void *, int);
typedef int (*CountFn)(void *);
typedef void *(*TextFn)(void *, void *, int);
typedef void *(*RectFn)(void *, void *);
typedef int (*RoleFn)(void *);
typedef void *(*StateFn)(void *, void *);
#define VCALL(iface, slot, type) ((type)((*(void ***)(iface))[slot]))

enum { ROLE_MENUBAR = 0x02, ROLE_POPUPMENU = 0x0B, ROLE_MENUITEM = 0x0C, ROLE_SEPARATOR = 0x15 };
/* QAccessible::State bits. */
enum { ST_DISABLED = 0, ST_CHECKABLE = 5, ST_CHECKED = 6, ST_HASPOPUP = 28 };

static char out[1 << 20];
static size_t outlen;

static void emit(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(out + outlen, sizeof out - outlen, fmt, ap);
    va_end(ap);
    if (n > 0) outlen = outlen + (size_t)n < sizeof out ? outlen + (size_t)n : sizeof out - 1;
}

static void emit_utf16(const unsigned short *s)
{
    emit("\"");
    for (; s && *s; s++) {
        unsigned c = *s;
        if (c >= 0xd800 && c <= 0xdbff && s[1] >= 0xdc00 && s[1] <= 0xdfff) {
            c = 0x10000 + ((c - 0xd800) << 10) + (s[1] - 0xdc00);
            s++;
        }
        if (c == '&') continue;   /* Qt's mnemonic marker ("&Plugins") */
        if (c == '"' || c == '\\') emit("\\%c", c);
        else if (c == '\n') emit("\\n");
        else if (c < 0x20) emit("\\u%04x", c);
        else if (c < 0x80) emit("%c", c);
        else if (c < 0x800) emit("%c%c", 0xc0 | c >> 6, 0x80 | (c & 63));
        else if (c < 0x10000) emit("%c%c%c", 0xe0 | c >> 12, 0x80 | (c >> 6 & 63), 0x80 | (c & 63));
        else emit("%c%c%c%c", 0xf0 | c >> 18, 0x80 | (c >> 12 & 63), 0x80 | (c >> 6 & 63), 0x80 | (c & 63));
    }
    emit("\"");
}

static void emit_action_icon(void *action);

/* A menu item's icon (its QAction's), saved as a PNG the first time it is seen. */
static void emit_icon(void *item)
{
    emit_action_icon(VCALL(item, V_OBJECT, ObjectFn)(item));   /* a menu item's object is its QAction */
}

static void emit_action_icon(void *action)
{
    if (!qt_action_icon || !qt_icon_null || !qt_icon_key || !qt_icon_pixmap || !qt_pixmap_save || !qt_from_utf8
            || !qt_icon_dtor || !qt_pixmap_dtor)
        return;
    if (!action) return;
    void *icon[2] = {0};   /* QIcon: one pointer */
    qt_action_icon(action, icon);
    if (!qt_icon_null(icon)) {
        unsigned long long key = (unsigned long long)qt_icon_key(icon);
        char path[MAX_PATH];
        snprintf(path, sizeof path, ICON_DIR "\\%016llx.png", key);
        if (GetFileAttributesA(path) == INVALID_FILE_ATTRIBUTES) {
            CreateDirectoryA(ICON_DIR, NULL);
            char tmp[MAX_PATH + 16];
            snprintf(tmp, sizeof tmp, "%s.part.png", path);
            void *pixmap[8] = {0};   /* QPixmap: 32 bytes */
            qt_icon_pixmap(icon, pixmap, 64, 64, 0 /* Normal */, 1 /* Off */);
            void *name = NULL;
            qt_from_utf8(&name, tmp, -1);
            char saved = qt_pixmap_save(pixmap, &name, "PNG", -1);
            qt_string_dtor(&name);
            qt_pixmap_dtor(pixmap);
            if (saved) MoveFileExA(tmp, path, MOVEFILE_REPLACE_EXISTING);
        }
        emit(",\"icon\":\"%016llx\"", key);
    }
    qt_icon_dtor(icon);
}

typedef struct { int ref, alloc, begin, end; void *array[1]; } ListData;   /* QListData::Data (Qt 5) */
static void *iface_of(HWND hwnd);
static void *find_menubar(void *root);
static HWND main_window;

static int list_actions(const void *widget, void **out, int max)
{
    ListData *list = (ListData *)qt_list_null;
    qt_widget_actions(widget, &list);   /* returned by value: through a hidden pointer after this */
    int n = 0;
    for (int k = list->begin; k < list->end && n < max; k++) out[n++] = list->array[k];
    return n;
}

static void *action_at(const void *menu, int index)
{
    void *actions[256];
    int n = list_actions(menu, actions, 256);
    return index >= 0 && index < n ? actions[index] : NULL;
}

/* MENU's actions as JSON items; PARENT the index of MENU's own action in the Plugins menu (-1: it is that). */
static void emit_actions(const void *menu, int parent)
{
    void *actions[256];
    int n = list_actions(menu, actions, 256), shown = 0;
    for (int i = 0; i < n; i++) {
        void *a = actions[i];
        if (qt_action_separator && qt_action_separator(a)) continue;
        if (qt_action_visible && !qt_action_visible(a)) continue;   /* (Save as Local Plugin... out of a place) */
        void *text = NULL;
        qt_action_text(a, &text);
        emit("%s{\"name\":", shown++ ? "," : "");
        emit_utf16(qt_utf16(&text));
        qt_string_dtor(&text);
        if (parent < 0) emit(",\"path\":\"%d\"", i); else emit(",\"path\":\"%d/%d\"", parent, i);
        emit(",\"enabled\":%s", qt_action_enabled && !qt_action_enabled(a) ? "false" : "true");
        if (qt_action_checkable && qt_action_checkable(a))
            emit(",\"checked\":%s", qt_action_checked && qt_action_checked(a) ? "true" : "false");
        emit_action_icon(a);
        void *sub = qt_action_menu(a);
        if (sub && parent < 0) {
            int away[2] = {5000, 0};   /* QPoint */
            if (qt_menu_popup && qt_hide) qt_menu_popup(sub, away, NULL);
            else if (qt_menu_about_to_show) qt_menu_about_to_show(sub);
            emit(",\"submenu\":true,\"items\":[");
            emit_actions(sub, i);
            emit("]");
            if (qt_menu_popup && qt_hide) qt_hide(sub);
        }
        emit("}");
    }
}

/* A menu of Studio's menu bar (QMenu), by its name ("File", "Plugins"). */
static void *menubar_menu(const char *want)
{
    void *root = main_window ? iface_of(main_window) : NULL, *bar = root ? find_menubar(root) : NULL;
    int n = bar ? VCALL(bar, V_CHILDCOUNT, CountFn)(bar) : 0;
    for (int i = 0; i < n; i++) {
        void *item = VCALL(bar, V_CHILD, ChildFn)(bar, i);
        if (!item) continue;
        void *name = NULL;
        VCALL(item, V_TEXT, TextFn)(item, &name, 0);
        char utf8[64] = {0};
        int k = 0;
        for (const unsigned short *c = qt_utf16(&name); c && *c && k < 60; c++)
            if (*c != '&' && *c < 0x80) utf8[k++] = (char)*c;
        qt_string_dtor(&name);
        if (strcmp(utf8, want)) continue;
        void *action = VCALL(item, V_OBJECT, ObjectFn)(item);
        return action && qt_action_menu ? qt_action_menu(action) : NULL;
    }
    return NULL;
}

static void *plugins_menu(void) { return menubar_menu("Plugins"); }

/* An action's text as plain ASCII: no "&" mnemonics, no shortcut after a tab. */
static void action_name(void *action, char *out, int size)
{
    void *text = NULL;
    qt_action_text(action, &text);
    int k = 0;
    for (const unsigned short *c = qt_utf16(&text); c && *c && *c != '\t' && k < size - 1; c++)
        if (*c != '&' && *c < 0x80) out[k++] = (char)*c;
    out[k] = 0;
    qt_string_dtor(&text);
}

/* The action named one of NAMES ("A|B|C") in MENU, or in a submenu of it (filled first, as opening it would). */
static void *find_action(void *menu, const char *names, int depth)
{
    void *actions[256];
    int n = list_actions(menu, actions, 256);
    for (int i = 0; i < n; i++) {
        if (qt_action_separator && qt_action_separator(actions[i])) continue;
        char name[128];
        action_name(actions[i], name, sizeof name);
        for (const char *p = names; *p; ) {
            const char *end = strchr(p, '|');
            size_t len = end ? (size_t)(end - p) : strlen(p);
            if (len && strlen(name) == len && !strncmp(name, p, len)) return actions[i];
            p += len + (end ? 1 : 0);
        }
    }
    for (int i = 0; i < n && depth < 2; i++) {
        void *sub = qt_action_menu ? qt_action_menu(actions[i]) : NULL;
        if (!sub) continue;
        if (qt_menu_about_to_show) qt_menu_about_to_show(sub);
        void *found = find_action(sub, names, depth + 1);
        if (found) return found;
    }
    return NULL;
}

/* An action pressed after the request has answered (a menu item that opens a modal dialog runs its own loop until
   the dialog closes: pressed during the request, the request would wait for that). */
static void *deferred_action;
#define DEFERRED_PRESS 0x5d2
/* A click let go in a popup (Explorer's Insert Object list): after it is handled, was it on the text field with the
   focus (the list's "Search object"; it has the focus from the first, so a click elsewhere in the list is not)?
   Counted in "popups": the app brings up Android's keyboard. */
#define DEFERRED_CLICK 0x5d4
static int text_taps;
static POINT click_at;

/* One child of a menu or menu bar as JSON; returns 0 if it is neither an item nor a separator. */
static int emit_item(void *item, int first)
{
    int role = VCALL(item, V_ROLE, RoleFn)(item);
    if (role != ROLE_MENUITEM && role != ROLE_SEPARATOR) return 0;
    int r[4] = {0};   /* QRect: x1, y1, x2, y2 (inclusive) */
    VCALL(item, V_RECT, RectFn)(item, r);
    if (!first) emit(",");
    if (role == ROLE_SEPARATOR) {
        emit("{\"separator\":true,\"rect\":[%d,%d,%d,%d]}", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1);
        return 1;
    }
    uint64_t state = 0;
    VCALL(item, V_STATE, StateFn)(item, &state);
    void *name = NULL;   /* QString (one pointer) */
    VCALL(item, V_TEXT, TextFn)(item, &name, 0 /* QAccessible::Name */);
    emit("{\"name\":");
    emit_utf16(qt_utf16(&name));
    qt_string_dtor(&name);
    emit(",\"rect\":[%d,%d,%d,%d],\"enabled\":%s", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1,
         state >> ST_DISABLED & 1 ? "false" : "true");
    if (state >> ST_CHECKABLE & 1) emit(",\"checked\":%s", state >> ST_CHECKED & 1 ? "true" : "false");
    if (state >> ST_HASPOPUP & 1 || VCALL(item, V_CHILDCOUNT, CountFn)(item) > 0) emit(",\"submenu\":true");
    emit_icon(item);
    emit("}");
    return 1;
}

static int emit_children(void *iface)
{
    int n = VCALL(iface, V_CHILDCOUNT, CountFn)(iface), shown = 0;
    for (int i = 0; i < n && i < 500; i++) {
        void *child = VCALL(iface, V_CHILD, ChildFn)(iface, i);
        if (child) shown += emit_item(child, shown == 0);
    }
    return shown;
}

/*
 * A dialog's texts, buttons or checkboxes, in tree order. UI Automation under Wine reads Studio's
 * QMessageBox ("Save changes?") as an empty tree; Qt's own interface has its labels and buttons.
 */
enum { ROLE_STATICTEXT = 0x29, ROLE_EDITABLETEXT = 0x2A, ROLE_PUSHBUTTON = 0x2B, ROLE_CHECKBOX = 0x2C, ST_INVISIBLE = 17 };
static int dialog_shown;

static int dialog_items(void *iface, int want, int depth)
{
    if (depth == 0) dialog_shown = 0;
    int n = VCALL(iface, V_CHILDCOUNT, CountFn)(iface);
    for (int i = 0; i < n && i < 200; i++) {
        void *c = VCALL(iface, V_CHILD, ChildFn)(iface, i);
        if (!c) continue;
        uint64_t state = 0;
        VCALL(c, V_STATE, StateFn)(c, &state);
        if (state >> ST_INVISIBLE & 1) continue;
        int role = VCALL(c, V_ROLE, RoleFn)(c);
        if (role == want) {
            void *name = NULL;
            VCALL(c, V_TEXT, TextFn)(c, &name, 0 /* QAccessible::Name */);
            const unsigned short *s = qt_utf16(&name);
            if (!s || !*s) {   /* a label without a name: its value */
                qt_string_dtor(&name);
                name = NULL;
                VCALL(c, V_TEXT, TextFn)(c, &name, 2 /* QAccessible::Value */);
                s = qt_utf16(&name);
            }
            if (s && *s) {
                int r[4] = {0};
                VCALL(c, V_RECT, RectFn)(c, r);
                if (dialog_shown++) emit(",");
                if (want == ROLE_STATICTEXT) emit_utf16(s);
                else {
                    emit("{\"name\":");
                    emit_utf16(s);
                    emit(",\"rect\":[%d,%d,%d,%d],\"enabled\":%s", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1,
                         state >> ST_DISABLED & 1 ? "false" : "true");
                    if (want == ROLE_CHECKBOX) emit(",\"on\":%s", state >> ST_CHECKED & 1 ? "true" : "false");
                    emit("}");
                }
            }
            qt_string_dtor(&name);
        } else if (depth < 8) {
            dialog_items(c, want, depth + 1);
        }
    }
    return dialog_shown;
}

static HWND windows[64];
static int nwindows;
static long main_area;

static BOOL CALLBACK collect(HWND hwnd, LPARAM unused)
{
    DWORD pid = 0;
    RECT r;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != GetCurrentProcessId() || !IsWindowVisible(hwnd) || !GetWindowRect(hwnd, &r)) return TRUE;
    long area = (long)(r.right - r.left) * (r.bottom - r.top);
    if (area > main_area) { main_area = area; main_window = hwnd; }
    if (nwindows < 64) windows[nwindows++] = hwnd;
    return TRUE;
}


/* The main window's DockPanelManager: a QObject child of it (Qt's findChildren). */
static void *panel_manager(void)
{
    void *root = main_window ? qt_find((uintptr_t)main_window) : NULL;
    if (!root || !qtn_manager_meta || !qt_find_children || !qt_list_null || !qt_from_utf8) return NULL;
    void *name = NULL;
    qt_from_utf8(&name, "", 0);
    ListData *list = (ListData *)qt_list_null;
    qt_find_children(root, &name, qtn_manager_meta, &list, 1 /* Qt::FindChildrenRecursively */);
    qt_string_dtor(&name);
    /* The list's storage is left to Qt's allocator (a pointer per request). */
    return list->end > list->begin ? list->array[list->begin] : NULL;
}

/* Studio's document panels (the place and each open script), from the manager. The panels are not QObject
 * children of any window, so findChildren from the windows found none. */
static PanelListFn qtn_widget_list;
typedef void (*ClosePanelFn)(void *, void *);   /* DockPanelManager::closeDockPanel(DockWidgetPanel *) */
static ClosePanelFn qtn_close_panel;   /* DockPanelManager::widgetPanelList() const: the tool panels */

static int panel_list(PanelListFn fn, void **found, int max)
{
    void *manager = panel_manager();
    if (!manager || !fn || !qtn_widget) return 0;
    ListData *list = (ListData *)qt_list_null;
    fn(manager, &list);   /* returned by value: through a hidden pointer after this */
    int n = 0;
    for (int k = list->begin; k < list->end && n < max; k++) found[n++] = list->array[k];
    return n;
}

static int document_panels(void **found, int max) { return panel_list(qtn_panel_list, found, max); }

/* The panel floatscript put in a window of its own (its window holds the scripts opened since), while it is
 * still one of Studio's document panels. */
static void *floated_panel;

static int panel_rect(void *panel, int r[4]);

static void *script_window_panel(void)
{
    void *panels[64];
    int n = document_panels(panels, 64);
    for (int i = 0; i < n; i++)
        if (panels[i] == floated_panel) return floated_panel;
    /* Lost track of it (Studio reshuffles documents when one closes): any shown panel in a window of its own. */
    void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
    for (int i = 0; i < n && main_widget && qt_window_of; i++) {
        void *w = qtn_widget(panels[i]);
        void *top = w ? qt_window_of(w) : NULL;
        int r[4];
        if (top && top != main_widget && panel_rect(panels[i], r)) return floated_panel = panels[i];
    }
    return floated_panel = NULL;
}

static int same_text(const unsigned short *a, const char *b);

/* Tool panels the app has shown ("tool show"): painted in their own window, and the app's to hide. */
static void *painted_panels[8];
static int made_size[8][2];   /* the W x H each of their windows was made for (Wine reports a slightly different one) */
static POINT frame_off[8];    /* each window's Win32 position less the rectangle Qtitan was given (its frame) */
#define AWAY_X 4200           /* "hidden": right of any X screen (fill.py keeps it within 4096). Hidden for real, Qt
                                 stopped painting the window and showing it again drew nothing; moved away, it stays
                                 painted. (Windows end up at x <= ~6000 whatever they are given.) */
#define IS_AWAY(left) ((left) >= AWAY_X - 100)

static int away_x(int slot) { return AWAY_X + (slot % 2) * 700; }   /* apart: Qtitan put two in one window */

static int panel_slot(void *panel)
{
    for (int i = 0; i < 8; i++)
        if (painted_panels[i] == panel) return i;
    return -1;
}

static int app_shown(void *panel)
{
    for (int i = 0; i < 8; i++)
        if (painted_panels[i] == panel) return 1;
    return 0;
}

/* Whether PANEL's caption is NAME or starts with NAME and a space (ASCII names). */
static int caption_starts(void *panel, const char *name)
{
    const void *caption = qtn_caption ? qtn_caption(panel) : NULL;
    const unsigned short *text = caption ? qt_utf16(caption) : NULL;
    size_t k = 0;
    for (; text && name[k]; k++)
        if (text[k] != (unsigned char)name[k]) return 0;
    return text && k && (text[k] == 0 || text[k] == ' ');
}

/* The caption of PANEL, compared with UTF-8 NAME. */
static int panel_named(void *panel, const char *name)
{
    const void *caption = qtn_caption ? qtn_caption(panel) : NULL;
    return caption && same_text(qt_utf16(caption), name);
}

/* A panel's widget rectangle on screen (Qt's accessibility), and whether it is shown at all. */
static int panel_rect(void *panel, int r[4])
{
    void *w = qtn_widget ? qtn_widget(panel) : NULL;
    void *wi = w ? qt_query(w) : NULL;
    r[0] = r[1] = r[2] = r[3] = 0;
    if (!wi) return 0;
    VCALL(wi, V_RECT, RectFn)(wi, r);
    r[2] = r[2] - r[0] + 1;
    r[3] = r[3] - r[1] + 1;
    return r[2] > 100 && r[3] > 100;
}

/* Whether WIDGET is ANCESTOR or inside it. */
static int inside(void *widget, void *ancestor)
{
    for (int k = 0; widget && k < 64; widget = qt_parent(widget), k++)
        if (widget == ancestor) return 1;
    return 0;
}

/* The panel of the script on screen: the one holding the keyboard focus, else the active one. */
static void *script_panel(void)
{
    void *panels[64];
    int n = document_panels(panels, 64);
    void *focus = qt_focus ? qt_focus() : NULL;
    for (int i = 0; i < n; i++)
        if (focus && inside(focus, qtn_widget(panels[i]))) return panels[i];
    for (int i = 0; i < n; i++)
        if (qtn_active && qtn_active(panels[i])) return panels[i];
    return NULL;
}

static void *iface_of(HWND hwnd)
{
    void *widget = qt_find((uintptr_t)hwnd);
    return widget ? qt_query(widget) : NULL;
}

/* Breadth-first, a few levels down from the main window: its menu bar. */
static void *find_menubar(void *root)
{
    static void *level[512], *next[512];
    int n = 1;
    level[0] = root;
    for (int depth = 0; depth < 4 && n; depth++) {
        int m = 0;
        for (int i = 0; i < n; i++) {
            int count = VCALL(level[i], V_CHILDCOUNT, CountFn)(level[i]);
            for (int k = 0; k < count && k < 128; k++) {
                void *c = VCALL(level[i], V_CHILD, ChildFn)(level[i], k);
                if (!c) continue;
                if (VCALL(c, V_ROLE, RoleFn)(c) == ROLE_MENUBAR) return c;
                if (m < 512) next[m++] = c;
            }
        }
        memcpy(level, next, m * sizeof *level);
        n = m;
    }
    return NULL;
}

/* Whether a QString (UTF-16) equals a UTF-8 string, ASCII-only beyond that (titles are compared as given). */
static int same_text(const unsigned short *a, const char *b)
{
    if (!a) return 0;
    for (; *a && *b; a++, b++)
        if (*a != (unsigned char)*b) return 0;
    return !*a && !*b;
}

/* Breadth-first through the main window: the largest element named title (a docked plugin panel). Only the
 * dock's title bar is named after the panel, so a match short enough to be one stands for its parent (the dock,
 * title bar and content), or the grandparent when the parent is the title bar itself. */
static int find_named(void *root, const char *title, int out_rect[4])
{
    static void *level[2048], *next[2048], *up[2048], *next_up[2048];
    int n = 1, found = 0;
    long best = 0;
    level[0] = root;
    up[0] = NULL;
    for (int depth = 0; depth < 10 && n; depth++) {
        int m = 0;
        for (int i = 0; i < n; i++) {
            int count = VCALL(level[i], V_CHILDCOUNT, CountFn)(level[i]);
            for (int k = 0; k < count && k < 256; k++) {
                void *c = VCALL(level[i], V_CHILD, ChildFn)(level[i], k);
                if (!c) continue;
                void *name = NULL;
                VCALL(c, V_TEXT, TextFn)(c, &name, 0 /* QAccessible::Name */);
                int match = same_text(qt_utf16(&name), title);
                qt_string_dtor(&name);
                if (match) {
                    int r[4] = {0};
                    VCALL(c, V_RECT, RectFn)(c, r);
                    void *anc[2] = {level[i], up[i]};
                    for (int a = 0; a < 2 && r[3] - r[1] < 40 && anc[a] && anc[a] != root; a++) {
                        int p[4] = {0};
                        VCALL(anc[a], V_RECT, RectFn)(anc[a], p);
                        if (p[0] <= r[0] && p[1] <= r[1] && p[2] >= r[2] && p[3] >= r[3])
                            memcpy(r, p, sizeof r);
                    }
                    long area = (long)(r[2] - r[0] + 1) * (r[3] - r[1] + 1);
                    if (area > best) { best = area; memcpy(out_rect, r, sizeof r); found = 1; }
                }
                if (m < 2048) { next[m] = c; next_up[m] = level[i]; m++; }
            }
        }
        memcpy(level, next, m * sizeof *level);
        memcpy(up, next_up, m * sizeof *up);
        n = m;
    }
    return found;
}

/* Mobile mode keeps Studio's menus off screen (the app shows them). Off by default (desktop mode). */
static volatile int hide_menus, hide_suspended;
#define OFF_SCREEN (-30000)
#define WM_STUDIOMENU (WM_APP + 0x5d1)

static void hide_all_menus(void);
static VOID CALLBACK rehide(HWND unused, UINT msg, UINT_PTR id, DWORD time)
{
    KillTimer(NULL, id);
    hide_suspended = 0;
    hide_all_menus();
}

/*
 * A left click at screen point x,y of hwnd. Qt takes a mouse event's position from the cursor, and posted
 * mouse messages were ignored, so the click is mouse input (SendInput) at the item, and the cursor cannot go
 * off screen: a menu kept off screen comes back to where Studio put it first, and a posted message hides the
 * menus again once Studio has handled the click (a submenu it opened included).
 */
/* A left-button drag between two screen points, as from the mouse. Runs on its own thread: Studio's UI thread
 * has to run (Qt tracks the drag through its messages) while the drag moves. */
static DWORD WINAPI drag_thread(LPVOID arg)
{
    int *p = arg;
    SetCursorPos(p[0], p[1]);
    INPUT in = {0};
    in.type = INPUT_MOUSE;
    in.mi.dwFlags = MOUSEEVENTF_LEFTDOWN;
    SendInput(1, &in, sizeof in);
    Sleep(60);
    for (int k = 1; k <= 24; k++) {
        SetCursorPos(p[0] + (p[2] - p[0]) * k / 24, p[1] + (p[3] - p[1]) * k / 24);
        in.mi.dwFlags = MOUSEEVENTF_MOVE;
        in.mi.dx = in.mi.dy = 0;
        SendInput(1, &in, sizeof in);
        Sleep(30);
    }
    Sleep(500);   /* over a dock marker long enough for Qtitan to take it */
    in.mi.dwFlags = MOUSEEVENTF_LEFTUP;
    SendInput(1, &in, sizeof in);
    HeapFree(GetProcessHeap(), 0, p);
    return 0;
}

static void drag(int x, int y, int x2, int y2)
{
    int *p = HeapAlloc(GetProcessHeap(), 0, 4 * sizeof *p);
    if (!p) return;
    p[0] = x, p[1] = y, p[2] = x2, p[3] = y2;
    HANDLE t = CreateThread(NULL, 0, drag_thread, p, 0, NULL);
    if (t) CloseHandle(t);
    else HeapFree(GetProcessHeap(), 0, p);
}

static void post_click(HWND hwnd, int x, int y)
{
    RECT r;
    if (GetWindowRect(hwnd, &r) && r.left <= OFF_SCREEN / 2) {
        hide_suspended = 1;
        SetWindowPos(hwnd, NULL, r.left - OFF_SCREEN, r.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
        x -= OFF_SCREEN;
    }
    /* Input as from the mouse (Wine queues it like hardware input, with the cursor's position). */
    SetCursorPos(x, y);
    INPUT in[2] = {0};
    in[0].type = in[1].type = INPUT_MOUSE;
    in[0].mi.dwFlags = MOUSEEVENTF_LEFTDOWN;
    in[1].mi.dwFlags = MOUSEEVENTF_LEFTUP;
    SendInput(2, in, sizeof(INPUT));
    /* Posted messages come before input: hide again on a timer, after Studio has taken the click. */
    if (hide_suspended) SetTimer(NULL, 0, 300, rehide);
}

static void hide_if_menu(HWND hwnd)
{
    RECT r;
    if (!hide_menus || hide_suspended || !GetWindowRect(hwnd, &r) || r.left <= OFF_SCREEN / 2) return;
    if (!(GetWindowLongW(hwnd, GWL_STYLE) & WS_POPUP)) return;
    void *iface = iface_of(hwnd);
    if (!iface || VCALL(iface, V_ROLE, RoleFn)(iface) != ROLE_POPUPMENU) return;
    SetWindowPos(hwnd, NULL, OFF_SCREEN + r.left, r.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
}

static void hide_all_menus(void)
{
    nwindows = 0;
    main_window = NULL;
    main_area = 0;
    EnumWindows(collect, 0);
    for (int i = 0; i < nwindows; i++)
        if (windows[i] != main_window) hide_if_menu(windows[i]);
}

static LRESULT CALLBACK on_window(int code, WPARAM wp, LPARAM lp);
static HHOOK window_hook;
/* A request that floats or places panels is running (the windows shown meanwhile are the app's own doing). */
static volatile int in_run;

/* Mobile mode: a panel Studio floats by itself (a plugin's, InitialDockState.Float, or Manage Plugins) is kept off
   screen as it is shown, until the app places it ("tool float" moves that window): shown first where Studio put
   it, it was seen there, then moved, then laid out again. Panels the app floats (during a request) are left. */
/* Panels' windows kept off screen until the app places them: Studio moves a floating window to its saved place
   right after showing it, so it is moved off again whenever it comes back (up to 10 s, or until a request that
   places panels moves it, which takes it out of this list). */
static HWND kept_away[8];
static DWORD kept_since[8];

static void keep_away(HWND hwnd, const RECT *r)
{
    SetWindowPos(hwnd, NULL, OFF_SCREEN + r->left, r->top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
    int slot = -1;
    for (int i = 0; i < 8; i++) {
        if (kept_away[i] == hwnd) { slot = i; break; }
        if (slot < 0 && (!kept_away[i] || GetTickCount() - kept_since[i] > 10000)) slot = i;
    }
    if (slot >= 0) {
        if (kept_away[slot] != hwnd) kept_since[slot] = GetTickCount();
        kept_away[slot] = hwnd;
    }
}

static void moved(HWND hwnd)
{
    RECT r;
    for (int i = 0; i < 8; i++) {
        if (kept_away[i] != hwnd) continue;
        if (in_run || GetTickCount() - kept_since[i] > 10000) kept_away[i] = NULL;   /* placed by the app */
        else if (hide_menus && GetWindowRect(hwnd, &r) && r.left > OFF_SCREEN / 2) keep_away(hwnd, &r);
        return;
    }
}

/* Explorer's Insert Object list (ObjectInsertionContainerWidget, from its "+") opens beside the button, mostly off
   the panel's window the app shows: it is put inside that panel, centred, instead. Studio places it (showAt, and its
   event filter keeping a popup beside its anchor as it moves or resizes) by QWidget::move through its import table:
   that import is replaced, so the list is shown in its place from the first (moved after, it flashed black, then
   white, beside the button and then in the panel). */
static void write_code(unsigned char *at, const unsigned char *bytes, int n)
{
    DWORD old;
    VirtualProtect(at, n, PAGE_EXECUTE_READWRITE, &old);
    memcpy(at, bytes, n);
    VirtualProtect(at, n, old, &old);
    FlushInstructionCache(GetCurrentProcess(), at, n);
}

/* Where a popup at P goes: inside the strip panel nearest across. False when there is none. */
static RECT strip_panels[8];
static int nstrip_panels;
static LONG strip_from;

static BOOL CALLBACK collect_strip_panel(HWND hwnd, LPARAM unused)
{
    RECT r;
    if (nstrip_panels >= 8 || !IsWindowVisible(hwnd) || !GetWindowRect(hwnd, &r) || r.left < strip_from) return TRUE;
    void *widget = qt_find((uintptr_t)hwnd);
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    if (meta && !strcmp(qt_class_name(meta), "Qtitan::DockWindow")) strip_panels[nstrip_panels++] = r;
    return TRUE;
}

static int popup_place(RECT p, LONG *ox, LONG *oy)
{
    RECT main;
    if (!main_window || !GetWindowRect(main_window, &main)) return 0;
    nstrip_panels = 0;
    strip_from = main.right - 8;
    EnumWindows(collect_strip_panel, 0);
    int best = -1;
    LONG distance = 0;
    for (int i = 0; i < nstrip_panels; i++) {
        RECT *d = &strip_panels[i];
        LONG dx = p.right < d->left ? d->left - p.right : p.left > d->right ? p.left - d->right : 0;
        if (dx < 400 && (best < 0 || dx < distance)) best = i, distance = dx;
    }
    if (best < 0) return 0;
    RECT *d = &strip_panels[best];
    LONG w = p.right - p.left, h = p.bottom - p.top;
    /* Centred across the panel, at the height it opened at (kept inside the panel). */
    LONG x = d->left + ((d->right - d->left) - w) / 2;
    LONG y = p.top + h > d->bottom ? d->bottom - h : p.top;
    if (x < d->left) x = d->left;
    if (y < d->top) y = d->top;
    *ox = x, *oy = y;
    return 1;
}

static void (*qt_widget_move)(void *, const int *);   /* QWidget::move(const QPoint &): Qt's own */
static int *(*qt_frame_geometry)(const void *, int *);   /* QWidget::frameGeometry() -> QRect (x1, y1, x2, y2) */

/* Shown, it is first kept where the app shows nothing (the screen's bottom under the side panels) until drawn: in
   its place at once, it was black, then white, for a moment (off screen, Wine has nothing to draw it into). */
static HWND popup_hwnd;
static int popup_at[2], popup_ticks, popup_painted;
static UINT_PTR popup_timer;

static void CALLBACK popup_tick(HWND unused, UINT msg, UINT_PTR id, DWORD time)
{
    void *widget = popup_hwnd ? qt_find((uintptr_t)popup_hwnd) : NULL;
    popup_ticks++;
    if (widget && IsWindowVisible(popup_hwnd) && !(popup_painted && popup_ticks > popup_painted) && popup_ticks < 15)
        return;
    KillTimer(NULL, popup_timer);
    popup_timer = 0;
    popup_hwnd = NULL;
    if (widget) qt_widget_move(widget, popup_at);
}

static void studio_widget_move(void *widget, const int *at)
{
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    int frame[4];
    LONG x, y;
    /* (Only as its own window: in another one, its point is in that window, and winId would make it a native one.) */
    if (hide_menus && main_window && meta && qt_frame_geometry && qt_win_id && qt_window_of
            && !strcmp(qt_class_name(meta), "ObjectInsertionContainerWidget") && qt_window_of(widget) == widget) {
        qt_frame_geometry(widget, frame);
        RECT p = {at[0], at[1], at[0] + frame[2] - frame[0] + 1, at[1] + frame[3] - frame[1] + 1};
        if (popup_place(p, &x, &y)) {
            HWND hwnd = (HWND)qt_win_id(widget);
            popup_at[0] = (int)x, popup_at[1] = (int)y;
            RECT now;
            /* (Qt shows it first, at 0, 0, then Studio moves it beside its button.) */
            if (hwnd == popup_hwnd || !GetWindowRect(hwnd, &now) || now.left != x || now.top != y) {
                if (hwnd != popup_hwnd) {
                    popup_hwnd = hwnd;
                    popup_ticks = popup_painted = 0;
                    if (!popup_timer) popup_timer = SetTimer(NULL, 0, 40, popup_tick);
                }
                int away[2] = {popup_at[0], GetSystemMetrics(SM_CYSCREEN) - (frame[3] - frame[1] + 1)};
                qt_widget_move(widget, popup_timer && away[1] > popup_at[1] ? away : popup_at);
            } else {
                qt_widget_move(widget, popup_at);
            }
            return;
        }
    }
    qt_widget_move(widget, at);
}

/* Studio's import of QWidget::move made studio_widget_move. */
static void hook_widget_move(void)
{
    static int hooked;
    if (hooked || !qt_widget_move) return;
    hooked = 1;
    unsigned char *base = (unsigned char *)GetModuleHandleW(NULL);
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    IMAGE_DATA_DIRECTORY *dir = &nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    for (IMAGE_IMPORT_DESCRIPTOR *d = (IMAGE_IMPORT_DESCRIPTOR *)(base + dir->VirtualAddress); dir->Size && d->Name; d++) {
        if (_stricmp((const char *)base + d->Name, "Qt5Widgets.dll")) continue;
        for (void **slot = (void **)(base + d->FirstThunk); *slot; slot++)
            if (*slot == (void *)qt_widget_move) {
                void *mine = (void *)studio_widget_move;
                write_code((unsigned char *)slot, (const unsigned char *)&mine, sizeof mine);
            }
    }
}

static void hide_if_panel_window(HWND hwnd)
{
    RECT r;
    if (!hide_menus || in_run || !main_window || hwnd == main_window || GetAncestor(hwnd, GA_ROOT) != hwnd
            || !GetWindowRect(hwnd, &r) || r.left <= OFF_SCREEN / 2 || !qt_find || !qt_class_name) return;
    /* (Matched by class: as it is shown, the window is not yet its panel's topDockWindow.) */
    void *widget = qt_find((uintptr_t)hwnd);
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    if (meta && !strcmp(qt_class_name(meta), "Qtitan::DockWindow"))
        keep_away(hwnd, &r);
}

static LRESULT CALLBACK on_window(int code, WPARAM wp, LPARAM lp)
{
    CWPRETSTRUCT *m = (CWPRETSTRUCT *)lp;
    if (code == HC_ACTION && hide_menus && ((m->message == WM_SHOWWINDOW && m->wParam)
            || (m->message == WM_WINDOWPOSCHANGED && (((WINDOWPOS *)m->lParam)->flags & SWP_SHOWWINDOW)))) {
        hide_if_menu(m->hwnd);
        hide_if_panel_window(m->hwnd);
    } else if (code == HC_ACTION && m->message == WM_WINDOWPOSCHANGED) {
        moved(m->hwnd);
    }
    return CallNextHookEx(window_hook, code, wp, lp);
}

/* A popup of Studio's other than a menu: a frameless window, not the main one or a floating panel's. */
static int is_popup(HWND h)
{
    LONG style = GetWindowLongW(h, GWL_STYLE);
    if (h == main_window || !(style & WS_POPUP) || (style & WS_CAPTION) == WS_CAPTION) return 0;
    void *widget = qt_find((uintptr_t)h);
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    if (!meta || !strcmp(qt_class_name(meta), "Qtitan::DockWindow")) return 0;
    void *iface = iface_of(h);
    return !iface || VCALL(iface, V_ROLE, RoleFn)(iface) != ROLE_POPUPMENU;
}

/* Runs on Studio's UI thread. */
static void run(const char *cmd)
{
    outlen = 0;
    out[0] = 0;
    nwindows = 0;
    main_window = NULL;
    main_area = 0;
    EnumWindows(collect, 0);
    if (!strcmp(cmd, "read")) {
        int shown = 0;
        emit("{\"menus\":[");
        for (int i = 0; i < nwindows; i++) {
            if (windows[i] == main_window) continue;
            void *iface = iface_of(windows[i]);
            if (!iface || VCALL(iface, V_ROLE, RoleFn)(iface) != ROLE_POPUPMENU) continue;
            RECT r;
            GetWindowRect(windows[i], &r);
            emit("%s{\"hwnd\":%llu,\"rect\":[%ld,%ld,%ld,%ld],\"items\":[", shown ? "," : "",
                 (unsigned long long)(uintptr_t)windows[i], r.left, r.top, r.right - r.left, r.bottom - r.top);
            emit_children(iface);
            emit("]}");
            shown++;
        }
        POINT c = {0};
        GetCursorPos(&c);
        emit("],\"cursor\":[%ld,%ld]}\n", c.x, c.y);
    } else if (!strcmp(cmd, "menubar")) {
        void *root = main_window ? iface_of(main_window) : NULL, *bar = root ? find_menubar(root) : NULL;
        emit("{\"items\":[");
        if (bar) emit_children(bar);
        emit("]}\n");
    } else if (!strncmp(cmd, "click ", 6)) {
        unsigned long long hwnd = 0;
        int x = 0, y = 0;
        if (sscanf(cmd + 6, "%llu %d %d", &hwnd, &x, &y) == 3 && IsWindow((HWND)(uintptr_t)hwnd)) {
            post_click((HWND)(uintptr_t)hwnd, x, y);
            emit("{\"ok\":true}\n");
        } else {
            emit("{\"ok\":false}\n");
        }
    } else if (!strncmp(cmd, "clickmenubar ", 13)) {
        void *root = main_window ? iface_of(main_window) : NULL, *bar = root ? find_menubar(root) : NULL;
        int done = 0, n = bar ? VCALL(bar, V_CHILDCOUNT, CountFn)(bar) : 0;
        for (int i = 0; i < n && !done; i++) {
            void *item = VCALL(bar, V_CHILD, ChildFn)(bar, i);
            if (!item) continue;
            void *name = NULL;
            VCALL(item, V_TEXT, TextFn)(item, &name, 0);
            char utf8[256] = {0};
            int k = 0;
            for (const unsigned short *c = qt_utf16(&name); c && *c && k < 250; c++)
                if (*c != '&' && *c < 0x80) utf8[k++] = (char)*c;
            qt_string_dtor(&name);
            if (!strcmp(utf8, cmd + 13)) {
                int r[4] = {0};
                VCALL(item, V_RECT, RectFn)(item, r);
                post_click(main_window, (r[0] + r[2]) / 2, (r[1] + r[3]) / 2);
                done = 1;
            }
        }
        emit("{\"ok\":%s}\n", done ? "true" : "false");
    } else if (!strncmp(cmd, "find ", 5) || !strncmp(cmd, "float ", 6) || !strncmp(cmd, "dock ", 5)) {
        /* find TITLE: the panel's rect. float W H TITLE: a docked panel is a strip beside the viewport, so it is
         * floated (Studio docks with Qtitan, built into Studio: dragged off by its title bar) and its window sized
         * W x H at the screen's top right. dock TITLE: docks a floating panel back at the right. */
        int floating = cmd[1] == 'l', docking = *cmd == 'd', w = 0, h = 0, skip = 5;
        if (floating && sscanf(cmd + 6, "%d %d %n", &w, &h, &skip) >= 2) skip += 6;
        const char *title = cmd + skip;
        int r[4], found = 0;
        HWND where = NULL;
        long best = 0;
        for (int i = 0; i < nwindows; i++) {   /* a floating panel is a window of its own */
            void *iface = iface_of(windows[i]);
            int wr[4];
            if (!iface || VCALL(iface, V_ROLE, RoleFn)(iface) == ROLE_POPUPMENU || !find_named(iface, title, wr))
                continue;
            long area = (long)(wr[2] - wr[0] + 1) * (wr[3] - wr[1] + 1);
            if (area > best) { best = area; memcpy(r, wr, sizeof r); where = windows[i]; found = 1; }
        }
        int floated = found && where != main_window;
        static DWORD dragging_until;
        RECT screen;
        GetWindowRect(GetDesktopWindow(), &screen);
        if (found && GetTickCount() < dragging_until) {
            /* a drag is still moving it */
        } else if (found && floating && !floated) {
            /* Dragged off by its title bar onto the viewport, away from Qtitan's dock markers. Only when the
             * title bar is what is there (a blind drag pulled the viewport itself out of the window). */
            POINT at = {r[0] + 40, r[1] + 11};
            if (GetAncestor(WindowFromPoint(at), GA_ROOT) == main_window) {
                drag(at.x, at.y, r[0] - 500 > 200 ? r[0] - 500 : 200, 300);
                dragging_until = GetTickCount() + 2000;
            }
        } else if (found && docking && floated) {
            /* Raised, then dragged by its title bar onto the right arm of the marker cross Qtitan shows at the
             * middle of the area under the pointer (the viewport's, 12 px above the main window's middle). */
            RECT win, main;
            SetWindowPos(where, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
            GetWindowRect(where, &win);
            GetWindowRect(main_window, &main);
            POINT at = {win.left + 60, win.top + 5};
            if (GetAncestor(WindowFromPoint(at), GA_ROOT) == where) {
                drag(at.x, at.y, (main.left + main.right) / 2 + 35, (main.top + main.bottom) / 2 - 12);
                dragging_until = GetTickCount() + 2000;
            }
        } else if (found && floating && w > 40 && h > 40) {
            int x = screen.right - w - 8, y = 28;
            RECT now;
            if (GetWindowRect(where, &now) && (now.left != x || now.top != y || now.right - now.left != w || now.bottom - now.top != h))
                SetWindowPos(where, HWND_TOP, x, y, w, h, SWP_NOACTIVATE);
            r[0] = x, r[1] = y, r[2] = x + w - 1, r[3] = y + h - 1;
        }
        if (found)
            emit("{\"rect\":[%d,%d,%d,%d],\"floating\":%s}", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1,
                 floated ? "true" : "false");
        else
            emit("{\"rect\":null}");
    } else if (!strcmp(cmd, "classes")) {
        /* Debugging: the class of every object under each window (QObject::metaObject is virtual slot 0). */
        emit("{\"windows\":[");
        for (int i = 0; i < nwindows; i++) {
            void *root = qt_find((uintptr_t)windows[i]);
            emit("%s{\"main\":%s,\"objects\":[", i ? "," : "", windows[i] == main_window ? "true" : "false");
            if (root && qt_find_children && qt_object_meta && qt_class_name) {
                void *name = NULL;
                qt_from_utf8(&name, "", 0);
                struct { int ref, alloc, begin, end; void *array[1]; } *list = (void *)qt_list_null;
                qt_find_children(root, &name, qt_object_meta, &list, 1);
                qt_string_dtor(&name);
                int shown = 0;
                for (int k = list->begin; k < list->end && shown < 2000; k++) {
                    void *o = list->array[k];
                    const void *meta = ((const void *(*)(const void *))((*(void ***)o)[0]))(o);
                    const char *cls = meta ? qt_class_name(meta) : "?";
                    if (strncmp(cls, "Qtitan", 6) && !strstr(cls, "Dock") && !strstr(cls, "Script")) continue;
                    emit("%s\"%s\"", shown++ ? "," : "", cls);
                }
            }
            emit("]}");
        }
        emit("]}\n");
    } else if (!strcmp(cmd, "docpanels") || !strcmp(cmd, "widgetpanels")) {
        void *panels[64];
        int n = cmd[0] == 'd' ? document_panels(panels, 64) : panel_list(qtn_widget_list, panels, 64);
        void *focus = qt_focus ? qt_focus() : NULL;
        emit("{\"panels\":[");
        for (int i = 0; i < n; i++) {
            void *w = qtn_widget(panels[i]);
            void *wi = w ? qt_query(w) : NULL;
            int r[4] = {0};
            if (wi) VCALL(wi, V_RECT, RectFn)(wi, r);
            emit("%s{\"caption\":", i ? "," : "");
            const void *caption = qtn_caption ? qtn_caption(panels[i]) : NULL;
            const unsigned short *text = caption ? qt_utf16(caption) : NULL;
            if (text) emit_utf16(text); else emit("\"\"");
            emit(",\"active\":%s,\"focus\":%s,\"rect\":[%d,%d,%d,%d]}",
                 qtn_active && qtn_active(panels[i]) ? "true" : "false",
                 focus && w && inside(focus, w) ? "true" : "false", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1);
        }
        emit("]}\n");
    } else if (!strncmp(cmd, "floatscript ", 12)) {
        /* floatscript X Y W H [CAPTION]: the script by name when given. Studio's active script is not always
           Qtitan's: one left behind by a closed floating window stays hidden (0x0) while the place keeps focus. */
        int x = 0, y = 0, w = 0, h = 0, used = 0;
        char name[256] = {0};
        void *panel = NULL;
        if (sscanf(cmd + 12, "%d %d %d %d%n", &x, &y, &w, &h, &used) == 4 && w > 100 && h > 100) {
            sscanf(cmd + 12 + used, " %255[^\n]", name);
            if (name[0]) {
                void *panels[64];
                int n = document_panels(panels, 64);
                for (int i = 0; i < n && !panel; i++)
                    if (panel_named(panels[i], name)) panel = panels[i];
            } else {
                panel = script_panel();
            }
        }
        void *manager = panel && qtn_manager ? qtn_manager(panel) : NULL;
        if (!manager || !qtn_add_window) {
            emit("{\"ok\":false}\n");
            return;
        }
        int rect[4] = {x, y, x + w - 1, y + h - 1};   /* QRect keeps its corners */
        void *window = qtn_add_window(manager, panel, rect);
        if (window) floated_panel = panel;
        /* With no window manager Wine put the new window somewhere else, leaving Qtitan's resize frame
           (4 px strips) at the rectangle: give the window itself the rectangle. */
        void *top = qtn_top_window ? qtn_top_window(panel) : NULL;
        if (top && qt_set_geometry) qt_set_geometry(top, rect);
        /* Out of the main window, Studio took its current document (the place) for the active one: the script
           is made active again. (Not Studio's script dock group: a script docked back with insertDocumentPanel
           went straight back into that window, and moving the open scripts into it made a second window.) */
        if (window && qtn_activate) qtn_activate(panel);
        /* The keyboard focus in it too (Studio's active script follows it): left in Studio's window, Studio went
           back to the place. */
        void *pw = window && qtn_widget ? qtn_widget(panel) : NULL;
        if (top && qt_activate_window) qt_activate_window(top);
        if (pw && qt_set_focus) qt_set_focus(pw);
        emit("{\"ok\":%s}\n", window ? "true" : "false");
    } else if (!strncmp(cmd, "placescript ", 12) || !strcmp(cmd, "hidescript") || !strcmp(cmd, "showscript")) {
        /* The script window: moved and sized (placescript X Y W H), hidden for the 3D view, shown again. */
        void *panel = script_window_panel();
        void *top = panel && qtn_top_window ? qtn_top_window(panel) : NULL;
        int x = 0, y = 0, w = 0, h = 0, ok = top != NULL;
        if (ok && cmd[0] == 'p' && sscanf(cmd + 12, "%d %d %d %d", &x, &y, &w, &h) == 4 && w > 100 && h > 100
                && qt_set_geometry) {
            int rect[4] = {x, y, x + w - 1, y + h - 1};
            qt_set_geometry(top, rect);
        } else if (ok && cmd[0] == 'h' && qt_hide) {
            qt_hide(top);
        } else if (ok && cmd[0] == 's' && qt_show) {
            qt_show(top);
            if (qt_raise) qt_raise(top);
        } else {
            ok = 0;
        }
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
    } else if (!strcmp(cmd, "dockscript")) {
        /* The floated script(s) back among the main window's documents: DockWidgetPanel::setFloat(false) on each
           panel in its window (the window closes with the last one). */
        /* Every document panel whose window is not the main window: what is floating does not depend on
           remembering what was floated (closing it made Studio float and reshuffle documents). */
        void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
        void *panels[64];
        int n = main_widget && qtn_set_float && qt_window_of ? document_panels(panels, 64) : 0, docked = 0;
        void *shown = NULL;   /* the main window's document on screen (the place): on top again after docking */
        for (int i = 0; i < n && !shown; i++) {
            void *w = qtn_widget(panels[i]);
            int r[4];
            if (w && qt_window_of(w) == main_widget && panel_rect(panels[i], r)) shown = panels[i];
        }
        for (int i = 0; i < n; i++) {
            void *w = qtn_widget(panels[i]);
            void *top = w ? qt_window_of(w) : NULL;
            int r[4];
            if (top && top != main_widget && panel_rect(panels[i], r)) { qtn_set_float(panels[i], 0); docked++; }
        }
        if (docked && shown && qtn_activate) qtn_activate(shown);
        floated_panel = NULL;
        emit("{\"ok\":%s}\n", docked ? "true" : "false");
    } else if (!strncmp(cmd, "tool ", 5)) {
        /* Studio's own tool panels (Explorer, Properties) as the app's EXPLORER and PROPERTIES tabs, each in a
           window of its own the app's shape, like the script window (floatscript):
             tool show X Y W H NAME  floated at the rectangle (raised, when it is already up)
             tool float X Y W H NAME the same for a plugin's panel: made again unless it is up (a plugin
                                     closes its panel, and its window moved back showed only Qtitan's frame)
             tool move DX DY NAME    its window moved by DX, DY (the app's bar over a plugin's panel dragged)
             tool hide NAME          its window out of sight (Win32 only: still open and floating for Qt)
             tool park W H NAME      the same, floated first at (6, 4) W x H if it is docked in the main window
                                     (Studio docks Explorer beside the 3D view when it starts)
             tool dock NAME          back in the main window (desktop mode)
             tool bar H NAME         its own title bar at least H pixels tall, its text larger to match (dragged
                                     with a finger); dragged, it no longer docks into the main window
           NAME is the caption's start: Properties is "Properties - Part "Baseplate"" with a selection. */
        char op[8] = {0}, name[128] = {0};
        int x = 0, y = 0, w = 0, h = 0, n = 0;
        int fresh = !strncmp(cmd + 5, "float ", 6);   /* a plugin's panel: Studio closes it with the plugin */
        if (!strncmp(cmd + 5, "show ", 5) || fresh) {
            n = sscanf(cmd + (fresh ? 11 : 10), "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "show");
        } else if (!strncmp(cmd + 5, "bar ", 4)) {
            n = sscanf(cmd + 9, "%d %127[^\n]", &h, name) == 2;
            strcpy(op, "bar");
        } else if (!strncmp(cmd + 5, "move ", 5)) {
            n = sscanf(cmd + 10, "%d %d %127[^\n]", &x, &y, name) == 3;
            strcpy(op, "move");
        } else if (!strncmp(cmd + 5, "park ", 5)) {
            n = sscanf(cmd + 10, "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "park");
        } else {
            n = sscanf(cmd + 5, "%7s %127[^\n]", op, name) == 2;
        }
        void *panels[64], *panel = NULL;
        int count = n ? panel_list(qtn_widget_list, panels, 64) : 0;
        for (int i = 0; i < count && !panel; i++)
            if (caption_starts(panels[i], name)) panel = panels[i];
        void *manager = panel ? panel_manager() : NULL;
        void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
        void *widget = panel ? qtn_widget(panel) : NULL;
        if (!manager || !widget || !main_widget || !qt_window_of || !qtn_add_window || !qtn_top_window) {
            emit("{\"ok\":false}\n");
            return;
        }
        int r[4], shown = panel_rect(panel, r), docked = qt_window_of(widget) == main_widget;
        int ok = 1, created = 0;
        RECT wnd_away;
        /* Its own window, hidden or shown only at the Win32 level: Qt and Qtitan keep it open and floating, so
           showing it again is immediate (re-floating took seconds and docked it into the main window for a
           moment, narrowing the 3D view). */
        void *own = !docked ? qtn_top_window(panel) : NULL;
        HWND hwnd = own && qt_win_id ? (HWND)qt_win_id(own) : NULL;
        if (!strcmp(op, "close")) {   /* tool close NAME: closed, as its window's close button does */
            if (qtn_close_panel) qtn_close_panel(manager, panel);
            ok = qtn_close_panel != NULL;
        } else if (!strcmp(op, "move")) {
            RECT at;
            ok = hwnd && IsWindowVisible(hwnd) && GetWindowRect(hwnd, &at);
            if (ok) SetWindowPos(hwnd, HWND_TOP, at.left + x, at.top + y, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE);
        } else if (!strcmp(op, "bar")) {
            void *bar = qtn_title_bar ? qtn_title_bar(panel) : NULL;
            ok = bar != NULL && h > 0 && h < 400;
            /* Dragged by that bar, Qtitan showed the main window as docking targets ("Empty Docking Area" over a
               black 3D view) until it was dropped: no docking by dragging while the app floats panels. */
            if (ok && qtn_set_allow_docking) qtn_set_allow_docking(manager, 0);
            /* And the window itself moves with the finger (not outlines drawn over the screen). */
            if (ok && qtn_set_full_drag) qtn_set_full_drag(manager, 1);
            if (ok && qtn_allowed_areas && qtn_set_allowed_areas) {
                int known = 0, free_slot = -1;
                for (int i = 0; i < 16; i++) {
                    if (undockable[i] == panel) known = 1;
                    if (!undockable[i] && free_slot < 0) free_slot = i;
                }
                if (!known && free_slot >= 0) {
                    int areas = 0;
                    qtn_allowed_areas(panel, &areas);
                    undockable[free_slot] = panel;
                    undockable_areas[free_slot] = areas;
                    qtn_set_allowed_areas(panel, 0);   /* Qtitan::NoDockPanelArea */
                }
            }
            int done = 0, free_slot = -1;
            for (int i = 0; i < 16; i++) {
                if (tall_bars[i] == bar) done = 1;
                if (!tall_bars[i] && free_slot < 0) free_slot = i;
            }
            void *bi = ok ? qt_query(bar) : NULL;
            int br[4] = {0};
            if (bi) VCALL(bi, V_RECT, RectFn)(bi, br);
            int now = br[3] - br[1] + 1;
            if (ok && !done && now > 4 && h > now && qt_font_of && qt_font_copy && qt_set_font && qt_font_dtor) {
                double k = (double)h / now;
                if (k > 2.4) k = 2.4;
                void *font[4] = {0};   /* QFont: a pointer and the resolve mask */
                qt_font_copy(font, qt_font_of(bar));
                double points = qt_font_points ? qt_font_points(font) : -1;
                if (points > 0 && qt_font_set_points) qt_font_set_points(font, points * k);
                else if (qt_font_pixels && qt_font_set_pixels && qt_font_pixels(font) > 0)
                    qt_font_set_pixels(font, (int)(qt_font_pixels(font) * k + 0.5));
                qt_set_font(bar, font);
                qt_font_dtor(font);
                if (free_slot >= 0) tall_bars[free_slot] = bar;
            }
            /* The bar lays itself out once, its height then fixed by a strut (the larger of its font's line height and
               its buttons'): a strut of H on its layout makes it that tall. */
            void *layout = ok && !done && qt_widget_layout ? qt_widget_layout(bar) : NULL;
            if (layout && qt_add_strut) qt_add_strut(layout, h);
            if (layout && qt_layout_activate) qt_layout_activate(layout);
            if (ok && qt_set_min_height) qt_set_min_height(bar, h);
            /* Its buttons (close, the menu) as big as a fingertip too. */
            if (ok && !done && qt_find_children && qt_list_null && qt_from_utf8 && qt_button_meta && qt_set_fixed_size) {
                void *none = NULL;
                qt_from_utf8(&none, "", 0);
                ListData *list = (ListData *)qt_list_null;
                qt_find_children(bar, &none, qt_button_meta, (void *)&list, 1);
                qt_string_dtor(&none);
                int side = h * 3 / 4, icon[2] = {h / 2, h / 2};   /* QSize */
                for (int k = list->begin; k < list->end; k++) {
                    qt_set_fixed_size(list->array[k], side, side);
                    if (qt_set_icon_size) qt_set_icon_size(list->array[k], icon);
                }
            }
        } else if (!strcmp(op, "dock")) {
            if (qtn_set_allow_docking) qtn_set_allow_docking(manager, 1);
            for (int i = 0; i < 16; i++)
                if (undockable[i] == panel) {
                    if (qtn_set_allowed_areas) qtn_set_allowed_areas(panel, undockable_areas[i]);
                    undockable[i] = NULL;
                }
            if (!docked && qtn_set_float) qtn_set_float(panel, 0);
        } else if (!strcmp(op, "show") && w > 100 && h > 100 && fresh && hwnd && shown && IsWindowVisible(hwnd)
                   && GetWindowRect(hwnd, &wnd_away) && wnd_away.left < 4000 && qt_set_geometry) {
            /* A plugin's panel Studio floated itself (InitialDockState.Float), up on the screen: its window moved and
               sized where the app wants it, in one step. Made again (docked, then floated) it showed up three times
               before it settled. */
            int rect[4] = {x, y, x + w - 1, y + h - 1};
            qt_set_geometry(own, rect);
            SetWindowPos(hwnd, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
            if (qtn_activate) qtn_activate(panel);
            RedrawWindow(hwnd, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
        } else if (!strcmp(op, "show") && w > 100 && h > 100) {
            int rect[4] = {x, y, x + w - 1, y + h - 1};
            /* Floated again whenever it is not on screen: a closed panel opens that way, and showing the hidden
               window again brought back only Qtitan's frame strips, not the panel. A hidden window of its own
               (one Studio restored from its saved layout) is docked first: floated into it, the panel kept
               that window's old size whatever geometry it was given. */
            /* Panels shown here before: their window has been painted. One parked straight after it was made
               never was, and shown again at the Win32 level it was only Qtitan's frame: made again the first time. */
            int painted = 0, slot = -1;
            for (int i = 0; i < 8; i++)
                if (painted_panels[i] == panel) painted = !fresh, slot = i;
            if (!painted)
                for (int i = 0; i < 8 && slot < 0; i++)
                    if (!painted_panels[i]) painted_panels[slot = i] = panel;
            int sized = slot >= 0 && made_size[slot][0] == w && made_size[slot][1] == h;
            if (slot >= 0) made_size[slot][0] = w, made_size[slot][1] = h;   /* made (again) for it below if not */
            RECT away;
            (void)sized;   /* another size is shown as it is (the app fits it); "tool park" remakes it out of sight */
            if (hwnd && painted && IsWindowVisible(hwnd) && GetWindowRect(hwnd, &away)) {
                /* (Also one already shown: the strip moves when the screen changes size.) */
                /* Moved away by "tool hide" (or made away by "tool park"): at X, Y (the panel strip), on top. */
                if (frame_off[slot].x > -10000) {
                    SetWindowPos(hwnd, HWND_TOP, x + frame_off[slot].x, y + frame_off[slot].y, 0, 0,
                                 SWP_NOSIZE | SWP_NOACTIVATE);
                } else {
                    int rect[4] = {x, y, x + w - 1, y + h - 1};
                    if (qt_set_geometry) qt_set_geometry(own, rect);
                    SetWindowPos(hwnd, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
                }
                shown = panel_rect(panel, r);
            }
            if (hwnd && (!painted || !shown || !IsWindowVisible(hwnd))) {
                /* Never painted, or still not up after showing its window: made again. */
                if (qtn_set_float) qtn_set_float(panel, 0);
                docked = 1;
                shown = 0;
                hwnd = NULL;
            } else if (!shown && !docked && qtn_set_float) {
                qtn_set_float(panel, 0);
                docked = 1;
                hwnd = NULL;
            }
            if (docked || !shown) {
                qtn_add_window(manager, panel, rect);
                created = 1;
            }
            void *top = qtn_top_window(panel);
            if (top && created && qt_set_geometry) qt_set_geometry(top, rect);
            if (top && qt_show) qt_show(top);
            if (top && qt_raise) qt_raise(top);
            if (qtn_activate) qtn_activate(panel);
            ok = top != NULL;
            /* Painted before the answer: the app shows the window once it has it, never its blank first frame. */
            HWND shown_hwnd = top && qt_win_id ? (HWND)qt_win_id(top) : NULL;
            if (shown_hwnd) RedrawWindow(shown_hwnd, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
        } else if (!strcmp(op, "park") && app_shown(panel) && !(hwnd && w > 100 && h > 100 && panel_slot(panel) >= 0
                   && (made_size[panel_slot(panel)][0] != w || made_size[panel_slot(panel)][1] != h))) {
            /* Made already: left alone, unless it was made for another size (the phone turned). */
            (void)wnd_away;
        } else if (!strcmp(op, "park") && w > 100 && h > 100) {
            /* Its window made now at X, Y: its own place in the panel strip right of Studio's window, where it stays
               (each tab only changes the app's crop, nothing to paint). Places of their own: floated onto one
               rectangle, the second panel joined the first's window as a tab. */
            if (!docked && qtn_set_float) qtn_set_float(panel, 0);
            int slot = panel_slot(panel);
            for (int i = 0; i < 8 && slot < 0; i++)
                if (!painted_panels[i]) painted_panels[slot = i] = panel;
            int ax = x, rect[4] = {ax, y, ax + w - 1, y + h - 1};
            qtn_add_window(manager, panel, rect);
            void *top = qtn_top_window(panel);
            if (top && qt_set_geometry) qt_set_geometry(top, rect);
            hwnd = top && qt_win_id ? (HWND)qt_win_id(top) : NULL;
            RECT made;
            if (slot >= 0) {
                made_size[slot][0] = w, made_size[slot][1] = h;
                /* How Wine placed it against the rectangle (its frame): "tool show X Y" puts it at X, Y the same way. */
                if (hwnd && GetWindowRect(hwnd, &made))
                    frame_off[slot].x = made.left - ax, frame_off[slot].y = made.top - y;
                else
                    frame_off[slot].x = frame_off[slot].y = -10000;   /* placed by Qt instead (see show) */
            }
        } else if (!strcmp(op, "hide") || (!strcmp(op, "park") && w > 100 && h > 100)) {
            if (docked && shown && op[0] == 'p') {   /* docked beside the 3D view: its own window, out of sight */
                int rect[4] = {x, y, x + w - 1, y + h - 1};
                qtn_add_window(manager, panel, rect);
                void *top = qtn_top_window(panel);
                if (top && qt_set_geometry) qt_set_geometry(top, rect);
            }
            if (docked && shown && op[0] == 'p') {   /* just floated: its window (never the main window's) */
                own = qtn_top_window(panel);
                hwnd = own && qt_win_id ? (HWND)qt_win_id(own) : NULL;
            }
            int slot = panel_slot(panel);
            RECT at;
            if (hwnd && slot >= 0 && op[0] == 'h' && IsWindowVisible(hwnd) && GetWindowRect(hwnd, &at)) {
                /* The app's: moved off the screen, still painted, so it comes back at once. */
                SetWindowPos(hwnd, NULL, away_x(slot), at.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
                RedrawWindow(main_window, NULL, NULL, RDW_INVALIDATE | RDW_ERASE | RDW_ALLCHILDREN | RDW_UPDATENOW);
            } else if (hwnd) {
                ShowWindow(hwnd, SW_HIDE);
                /* With no compositor the uncovered part of Studio's window kept the panel's pixels (a grey block
                   over the 3D view for seconds, until Studio drew its next frame): redrawn now. */
                RedrawWindow(main_window, NULL, NULL, RDW_INVALIDATE | RDW_ERASE | RDW_ALLCHILDREN | RDW_UPDATENOW);
            }
        } else {
            ok = 0;
        }
        shown = panel_rect(panel, r);
        if (!hwnd && qt_window_of(widget) != main_widget) {
            own = qtn_top_window(panel);
            hwnd = own && qt_win_id ? (HWND)qt_win_id(own) : NULL;
        }
        RECT wnd = {0, 0, 0, 0};
        if (hwnd) GetWindowRect(hwnd, &wnd);
        emit("{\"ok\":%s,\"created\":%s,\"visible\":%s,\"window\":[%ld,%ld,%ld,%ld],\"rect\":", ok ? "true" : "false",
             created ? "true" : "false", hwnd && IsWindowVisible(hwnd) ? "true" : "false",
             wnd.left, wnd.top, wnd.right - wnd.left, wnd.bottom - wnd.top);
        if (shown) emit("[%d,%d,%d,%d]}\n", r[0], r[1], r[2], r[3]); else emit("null}\n");
    } else if (!strcmp(cmd, "pluginsmenu") || !strncmp(cmd, "pluginpress ", 12)) {
        /* pluginsmenu: Studio's Plugins menu and each toolbar's buttons, from the menus' actions (never opened):
           {"items":[{name, enabled, checked?, icon?, path, submenu?, items?}]}, path "I" or "I/J".
           pluginpress PATH: that action triggered, as a click on it would. */
        void *plugins = plugins_menu();
        if (plugins && qt_menu_about_to_show) qt_menu_about_to_show(plugins);
        if (!plugins || !qt_widget_actions || !qt_action_text || !qt_action_menu) {
            emit("{\"items\":null}\n");
            return;
        }
        if (cmd[6] == 'p') {
            int a = -1, b = -1, n = sscanf(cmd + 12, "%d/%d", &a, &b);
            void *action = n >= 1 ? action_at(plugins, a) : NULL;
            if (action && n == 2) {
                void *sub = qt_action_menu(action);
                if (sub && qt_menu_about_to_show) qt_menu_about_to_show(sub);
                action = sub ? action_at(sub, b) : NULL;
            }
            if (action && qt_action_trigger) qt_action_trigger(action);
            emit("{\"ok\":%s}\n", action && qt_action_trigger ? "true" : "false");
            return;
        }
        emit("{\"items\":[");
        emit_actions(plugins, -1);
        emit("]}\n");
    } else if (!strncmp(cmd, "menupress ", 10)) {
        /* menupress MENU|NAME[|NAME...]: that menu bar item's action pressed, as a click on it would, without the menu
           being opened (it showed for a moment, a black block where it had been): {"ok":b,"enabled":b}. */
        char menu_name[64] = {0};
        const char *bar = strchr(cmd + 10, '|');
        size_t len = bar ? (size_t)(bar - (cmd + 10)) : 0;
        if (len && len < sizeof menu_name) memcpy(menu_name, cmd + 10, len);
        void *menu = len && qt_widget_actions && qt_action_text ? menubar_menu(menu_name) : NULL;
        if (menu && qt_menu_about_to_show) qt_menu_about_to_show(menu);
        void *action = menu ? find_action(menu, bar + 1, 0) : NULL;
        int enabled = action && (!qt_action_enabled || qt_action_enabled(action));
        if (enabled && qt_action_trigger && main_window) {
            deferred_action = action;
            PostMessageW(main_window, WM_STUDIOMENU, 0, DEFERRED_PRESS);
        }
        emit("{\"ok\":%s,\"enabled\":%s}\n", enabled && qt_action_trigger ? "true" : "false", enabled ? "true" : "false");
    } else if (!strcmp(cmd, "popups")) {
        /* Studio's popups up now other than menus (Explorer's Insert Object list, from its "+"; put in its panel,
           studio_widget_move): {"popups":[[x,y,w,h]]}. The app shows them with the panel. */
        emit("{\"popups\":[");
        int shown = 0;
        for (int i = 0; i < nwindows; i++) {
            HWND h = windows[i];
            RECT r;
            if (h == popup_hwnd || !IsWindowVisible(h) || !is_popup(h) || !GetWindowRect(h, &r) || r.left <= OFF_SCREEN / 2
                    || r.right - r.left < 40 || r.bottom - r.top < 40)
                continue;
            emit("%s[%ld,%ld,%ld,%ld]", shown++ ? "," : "", r.left, r.top, r.right - r.left, r.bottom - r.top);
        }
        emit("],\"texttaps\":%d}\n", text_taps);
    } else if (!strcmp(cmd, "floaters")) {
        /* Panels shown in windows of their own other than the app's (Explorer, Properties, Output: "tool"): what
           a built-in plugin opened (Plugins > Manage Plugins), which the touch plugin does not report. */
        void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
        void *panels[64];
        int n = panel_list(qtn_widget_list, panels, 64), shown = 0, r[4];
        emit("{\"panels\":[");
        for (int i = 0; i < n && main_widget && qt_window_of; i++) {
            void *w = qtn_widget(panels[i]);
            if (!w || qt_window_of(w) == main_widget || !panel_rect(panels[i], r)) continue;
            if (caption_starts(panels[i], "Explorer") || caption_starts(panels[i], "Properties")
                    || caption_starts(panels[i], "Output")) continue;
            const void *caption = qtn_caption ? qtn_caption(panels[i]) : NULL;
            if (!caption) continue;
            emit(shown++ ? "," : "");
            emit_utf16(qt_utf16(caption));
        }
        emit("]}\n");
    } else if (!strncmp(cmd, "qd ", 3)) {
        /* qd OP CAPTION [ARGS]: OP setfloat N | groupfrom N | insertgroup | insertdoc | insertcentral N |
           activate | floatnamed X Y W H | reacquire (no caption) | track (floated_panel = it) */
        char op[32] = {0}, name[256] = {0};
        int a = 0, b = 0, c = 0, d = 0, n = sscanf(cmd + 3, "%31s %255[^|]|%d %d %d %d", op, name, &a, &b, &c, &d);
        void *panels[64], *panel = NULL, *manager = panel_manager();
        int count = document_panels(panels, 64), result = -1;
        for (int i = 0; i < count && n >= 2 && !panel; i++)
            if (panel_named(panels[i], name)) panel = panels[i];
        count = panel_list(qtn_widget_list, panels, 64);
        for (int i = 0; i < count && n >= 2 && !panel; i++)
            if (panel_named(panels[i], name)) panel = panels[i];
        if (!panel && name[0] == '#' && atoi(name + 1) < count) panel = panels[atoi(name + 1)];   /* #N: tool panel N */
        if (!strcmp(op, "reacquire") && manager && qtn_reacquire) { qtn_reacquire(manager); result = 1; }
        else if (!panel || !manager) result = -2;
        else if (!strcmp(op, "setfloat") && qtn_set_float) { qtn_set_float(panel, (char)a); result = 1; }
        else if (!strcmp(op, "groupfrom") && qtn_script_group) { qtn_script_group(manager, panel, (char)a); result = 1; }
        else if (!strcmp(op, "insertgroup") && qtn_insert_group) result = qtn_insert_group(manager, panel);
        else if (!strcmp(op, "insertdoc") && qtn_insert_document) { qtn_insert_document(manager, panel); result = 1; }
        else if (!strcmp(op, "insertcentral") && qtn_insert_central) result = qtn_insert_central(manager, panel, a);
        else if (!strcmp(op, "activate") && qtn_activate) { qtn_activate(panel); result = 1; }
        else if (!strcmp(op, "track")) { floated_panel = panel; result = 1; }
        else if (!strcmp(op, "floatnamed") && qtn_add_window && n >= 6) {
            int rect[4] = {a, b, a + c - 1, b + d - 1};
            void *window = qtn_add_window(manager, panel, rect);
            void *top = qtn_top_window ? qtn_top_window(panel) : NULL;
            if (top && qt_set_geometry) qt_set_geometry(top, rect);
            result = window != NULL;
        }
        emit("{\"result\":%d}\n", result);
    } else if (!strcmp(cmd, "scriptwindow")) {
        void *panel = script_window_panel();
        void *top = panel && qtn_top_window ? qtn_top_window(panel) : NULL;
        HWND hwnd = top && qt_win_id ? (HWND)qt_win_id(top) : NULL;
        RECT r;
        if (hwnd && GetWindowRect(hwnd, &r))
            emit("{\"rect\":[%ld,%ld,%ld,%ld],\"visible\":%s}\n", r.left, r.top, r.right - r.left, r.bottom - r.top,
                 IsWindowVisible(hwnd) ? "true" : "false");
        else
            emit("{\"rect\":null}\n");
    } else if (!strcmp(cmd, "scripteditor")) {
        /* The script on screen in the script windows (each script floats in one of its own, stacked in the panel
           strip): the one with the keyboard focus, else the active one, else any shown. */
        void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
        void *panels[64], *best = NULL, *focus = qt_focus ? qt_focus() : NULL;
        int n = document_panels(panels, 64), r[4], best_rect[4] = {0}, best_score = -1;
        for (int i = 0; i < n && main_widget && qt_window_of; i++) {
            void *w = qtn_widget(panels[i]);
            if (!w || qt_window_of(w) == main_widget || !panel_rect(panels[i], r)) continue;
            int score = focus && inside(focus, w) ? 2 : qtn_active && qtn_active(panels[i]) ? 1 : 0;
            if (score > best_score) { best = panels[i]; best_score = score; memcpy(best_rect, r, sizeof r); }
        }
        if (!best) {
            emit("{\"rect\":null}\n");
            return;
        }
        emit("{\"rect\":[%d,%d,%d,%d],\"caption\":", best_rect[0], best_rect[1], best_rect[2], best_rect[3]);
        const void *caption = qtn_caption ? qtn_caption(best) : NULL;
        if (caption) emit_utf16(qt_utf16(caption)); else emit("\"\"");
        emit("}\n");
    } else if (!strncmp(cmd, "docfloat ", 9)) {
        /* docfloat NAME: whether that document is in a window of its own (else in Studio's window). */
        void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
        void *panels[64];
        int n = document_panels(panels, 64), found = 0, floating = 0;
        for (int i = 0; i < n && !found; i++)
            if (panel_named(panels[i], cmd + 9)) {
                void *w = qtn_widget(panels[i]);
                found = 1;
                floating = w && qt_window_of && main_widget && qt_window_of(w) != main_widget;
            }
        emit("{\"found\":%s,\"floating\":%s}\n", found ? "true" : "false", floating ? "true" : "false");
    } else if (!strncmp(cmd, "showplace ", 10)) {
        void *floated = script_window_panel();
        void *top = floated && qtn_top_window ? qtn_top_window(floated) : NULL;
        void *panels[64], *place = NULL;
        int n = document_panels(panels, 64);
        for (int i = 0; i < n && !place; i++)
            if (panel_named(panels[i], cmd + 10)) place = panels[i];
        /* Hidden only over Studio's window (with no panel strip). In the strip it stays as it is: nothing of the
           3D view is under it, and a window Qt has hidden came back without its contents. */
        HWND top_hwnd = top && qt_win_id ? (HWND)qt_win_id(top) : NULL;
        RECT tr;
        RECT mr;
        int beside = top_hwnd && main_window && GetWindowRect(top_hwnd, &tr) && GetWindowRect(main_window, &mr)
                     && tr.left >= mr.right - 16;
        if (top && qt_hide && !beside) qt_hide(top);
        if (place && qtn_activate) qtn_activate(place);
        /* The keyboard focus there too: Studio's active script follows it, and with the script window left in the
           panel strip (not hidden) the focus stayed in it, so the place's tab still showed the script. */
        void *pw = place && qtn_widget ? qtn_widget(place) : NULL;
        void *pwin = pw && qt_window_of ? qt_window_of(pw) : NULL;
        /* A script's own window, stacked with the others' in the script place: on top (Qt's raise left the X
           stacking as it was). */
        HWND pwin_hwnd = pwin && qt_win_id && pwin != (main_window ? qt_find((uintptr_t)main_window) : NULL)
                         ? (HWND)qt_win_id(pwin) : NULL;
        if (pwin && qt_raise) qt_raise(pwin);
        if (pwin_hwnd) {
            SetWindowPos(pwin_hwnd, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
            BringWindowToTop(pwin_hwnd);
        }
        if (pwin && qt_activate_window) qt_activate_window(pwin);
        if (pw && qt_set_focus) qt_set_focus(pw);
        /* Its X window (Wine keeps the id on the window): fill.py raises it there, as neither raise above changes
           the X stacking of these frameless windows. */
        unsigned long xid = pwin_hwnd ? (unsigned long)(uintptr_t)GetPropA(pwin_hwnd, "__wine_x11_whole_window") : 0;
        emit("{\"ok\":%s,\"xid\":%lu}\n", place && qtn_activate ? "true" : "false", xid);
    } else if (!strcmp(cmd, "focus")) {
        void *w = qt_focus();
        void *iface = w ? qt_query(w) : NULL;
        if (!iface) {
            emit("{}\n");
            return;
        }
        int r[4] = {0};
        VCALL(iface, V_RECT, RectFn)(iface, r);
        emit("{\"rect\":[%d,%d,%d,%d],\"role\":%d,\"parents\":[", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1,
             VCALL(iface, V_ROLE, RoleFn)(iface));
        int k = 0;
        for (void *p = qt_parent(w); p && k < 8; p = qt_parent(p), k++) {
            void *pi = qt_query(p);
            if (!pi) break;
            VCALL(pi, V_RECT, RectFn)(pi, r);
            emit("%s[%d,%d,%d,%d,%d]", k ? "," : "", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1, VCALL(pi, V_ROLE, RoleFn)(pi));
        }
        emit("]}\n");
    } else if (!strncmp(cmd, "dialog ", 7)) {
        int w = 0, h = 0;
        HWND best = NULL;
        long best_score = -1;
        unsigned long want_xid = 0;
        if (sscanf(cmd + 7, "%d %d %lu", &w, &h, &want_xid) >= 2)
            for (int i = 0; i < nwindows; i++) {
                RECT r;
                if (windows[i] == main_window || !GetWindowRect(windows[i], &r)) continue;
                /* By its X window when the caller knows it: by size alone a floating panel of about the
                   dialog's size was read in its place. */
                if (want_xid && (unsigned long)(uintptr_t)GetPropA(windows[i], "__wine_x11_whole_window") == want_xid) {
                    best = windows[i];
                    break;
                }
                long score = labs((r.right - r.left) - w) + labs((r.bottom - r.top) - h);
                if (best_score < 0 || score < best_score) { best = windows[i]; best_score = score; }
            }
        void *iface = best ? iface_of(best) : NULL;
        if (!iface) {
            emit("{}\n");
            return;
        }
        WCHAR title[512] = {0};
        RECT r;
        GetWindowTextW(best, title, 512);
        GetWindowRect(best, &r);
        emit("{\"hwnd\":%llu,\"title\":", (unsigned long long)(uintptr_t)best);
        emit_utf16((const unsigned short *)title);
        emit(",\"rect\":[%ld,%ld,%ld,%ld]", r.left, r.top, r.right - r.left, r.bottom - r.top);
        RECT c;
        POINT origin = {0, 0};
        if (GetClientRect(best, &c) && ClientToScreen(best, &origin) && c.right > 0 && c.bottom > 0)
            emit(",\"client\":[%ld,%ld,%ld,%ld]", origin.x, origin.y, c.right, c.bottom);
        emit(",\"text\":[");
        dialog_items(iface, ROLE_STATICTEXT, 0);
        emit("],\"buttons\":[");
        dialog_items(iface, ROLE_PUSHBUTTON, 0);
        emit("],\"checks\":[");
        dialog_items(iface, ROLE_CHECKBOX, 0);
        emit("]}\n");
    } else if (!strncmp(cmd, "popupat ", 8)) {
        POINT pt = {0, 0};
        int popup = 0;
        if (sscanf(cmd + 8, "%ld %ld", &pt.x, &pt.y) == 2) {
            HWND at = WindowFromPoint(pt), root = at ? GetAncestor(at, GA_ROOT) : NULL;
            if (root && root != main_window && (GetWindowLongW(root, GWL_STYLE) & WS_POPUP)
                    && !(GetWindowLongW(root, GWL_STYLE) & WS_CAPTION)) {
                void *iface = iface_of(root);
                popup = !iface || VCALL(iface, V_ROLE, RoleFn)(iface) != ROLE_POPUPMENU;
            }
        }
        emit("{\"popup\":%s}\n", popup ? "true" : "false");
    } else if (!strncmp(cmd, "idle ", 5)) {
        if (qt_set_app_state) qt_set_app_state(cmd[5] == '1' ? QT_APP_INACTIVE : QT_APP_ACTIVE, 1);
        emit("{\"ok\":%s}\n", qt_set_app_state ? "true" : "false");
    } else if (!strncmp(cmd, "hide ", 5)) {
        hide_menus = cmd[5] == '1';
        if (hide_menus)
            for (int i = 0; i < nwindows; i++)
                if (windows[i] != main_window) hide_if_menu(windows[i]);
        emit("{\"ok\":true}\n");
    } else {
        emit("{}\n");
    }
}

/* A request handed to the UI thread: the hook sees the posted message and runs it there. */
static char pending[512];
static HANDLE done_event;
static HHOOK hook;
static DWORD hooked_thread;

static LRESULT CALLBACK on_message(int code, WPARAM wp, LPARAM lp)
{
    if (code == HC_ACTION && wp == PM_REMOVE && popup_hwnd && ((MSG *)lp)->hwnd == popup_hwnd
            && ((MSG *)lp)->message == WM_PAINT && !popup_painted)
        popup_painted = popup_ticks + 1;
    MSG *msg = (MSG *)lp;
    if (code == HC_ACTION && wp == PM_REMOVE && msg->message == WM_LBUTTONUP && hide_menus && main_window
            && is_popup(GetAncestor(msg->hwnd, GA_ROOT)))
        click_at = msg->pt, PostMessageW(main_window, WM_STUDIOMENU, 0, DEFERRED_CLICK);
    if (code == HC_ACTION && wp == PM_REMOVE && msg->message == WM_STUDIOMENU && msg->lParam == DEFERRED_CLICK) {
        void *focus = qt_focus ? qt_focus() : NULL;
        void *iface = focus ? qt_query(focus) : NULL;
        int r[4] = {0};   /* QRect: left, top, right, bottom (inclusive) */
        if (iface && VCALL(iface, V_ROLE, RoleFn)(iface) == ROLE_EDITABLETEXT) {
            VCALL(iface, V_RECT, RectFn)(iface, r);
            if (click_at.x >= r[0] && click_at.x <= r[2] && click_at.y >= r[1] && click_at.y <= r[3])
                text_taps++;
        }
    }
    if (code == HC_ACTION && wp == PM_REMOVE && msg->message == WM_STUDIOMENU && msg->lParam == 0x5d1) {
        /* The requests that float or place panels themselves (a plugin's button pressed, "pluginpress", opens the
           plugin's panel the way Studio does). */
        in_run = !strncmp(pending, "tool ", 5) || !strncmp(pending, "float", 5) || !strncmp(pending, "docfloat ", 9)
            || !strncmp(pending, "dock", 4) || !strncmp(pending, "placescript ", 12) || !strncmp(pending, "showscript", 10)
            || !strncmp(pending, "showplace ", 10) || !strncmp(pending, "qd ", 3);
        run(pending);
        in_run = 0;
        SetEvent(done_event);
    } else if (code == HC_ACTION && wp == PM_REMOVE && msg->message == WM_STUDIOMENU && msg->lParam == DEFERRED_PRESS) {
        void *action = deferred_action;
        deferred_action = NULL;
        if (action && qt_action_trigger) qt_action_trigger(action);
    }
    return CallNextHookEx(hook, code, wp, lp);
}

static int request(const char *cmd)
{
    nwindows = 0;
    main_window = NULL;
    main_area = 0;
    EnumWindows(collect, 0);
    if (!main_window) return 0;
    DWORD ui = GetWindowThreadProcessId(main_window, NULL);
    if (ui != hooked_thread) {
        if (hook) UnhookWindowsHookEx(hook);
        hook = SetWindowsHookExW(WH_GETMESSAGE, on_message, NULL, ui);
        hooked_thread = hook ? ui : 0;
        if (!hook) return 0;
        if (window_hook) UnhookWindowsHookEx(window_hook);
        window_hook = SetWindowsHookExW(WH_CALLWNDPROCRET, on_window, NULL, ui);
    }
    snprintf(pending, sizeof pending, "%s", cmd);
    ResetEvent(done_event);
    PostMessageW(main_window, WM_STUDIOMENU, 0, 0x5d1);
    return WaitForSingleObject(done_event, 3000) == WAIT_OBJECT_0;
}

static int resolve(void)
{
    HMODULE core = GetModuleHandleW(L"Qt5Core.dll"), gui = GetModuleHandleW(L"Qt5Gui.dll"),
            widgets = GetModuleHandleW(L"Qt5Widgets.dll");
    if (!core || !gui || !widgets) return 0;
    qt_find = (FindFn)(void *)GetProcAddress(widgets, "?find@QWidget@@SAPEAV1@_K@Z");
    qt_query = (QueryFn)(void *)GetProcAddress(gui, "?queryAccessibleInterface@QAccessible@@SAPEAVQAccessibleInterface@@PEAVQObject@@@Z");
    qt_utf16 = (Utf16Fn)(void *)GetProcAddress(core, "?utf16@QString@@QEBAPEBGXZ");
    qt_string_dtor = (StringDtorFn)(void *)GetProcAddress(core, "??1QString@@QEAA@XZ");
    qt_focus = (FocusFn)(void *)GetProcAddress(widgets, "?focusWidget@QApplication@@SAPEAVQWidget@@XZ");
    qt_set_app_state = (AppStateFn)(void *)GetProcAddress(gui, "?setApplicationState@QGuiApplicationPrivate@@SAXW4ApplicationState@Qt@@_N@Z");
    qt_parent = (ParentFn)(void *)GetProcAddress(widgets, "?parentWidget@QWidget@@QEBAPEAV1@XZ");
    qt_action_icon = (ActionIconFn)(void *)GetProcAddress(widgets, "?icon@QAction@@QEBA?AVQIcon@@XZ");
    qt_widget_actions = (ActionsFn)(void *)GetProcAddress(widgets, "?actions@QWidget@@QEBA?AV?$QList@PEAVQAction@@@@XZ");
    qt_action_text = (ActionTextFn)(void *)GetProcAddress(widgets, "?text@QAction@@QEBA?AVQString@@XZ");
    qt_action_separator = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isSeparator@QAction@@QEBA_NXZ");
    qt_action_enabled = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isEnabled@QAction@@QEBA_NXZ");
    qt_action_checkable = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isCheckable@QAction@@QEBA_NXZ");
    qt_action_checked = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isChecked@QAction@@QEBA_NXZ");
    qt_action_visible = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isVisible@QAction@@QEBA_NXZ");
    qt_action_menu = (ActionMenuFn)(void *)GetProcAddress(widgets, "?menu@QAction@@QEBAPEAVQMenu@@XZ");
    qt_action_trigger = (ActionTriggerFn)(void *)GetProcAddress(widgets, "?trigger@QAction@@QEAAXXZ");
    qt_menu_about_to_show = (MenuSignalFn)(void *)GetProcAddress(widgets, "?aboutToShow@QMenu@@QEAAXXZ");
    qt_menu_popup = (MenuPopupFn)(void *)GetProcAddress(widgets, "?popup@QMenu@@QEAAXAEBVQPoint@@PEAVQAction@@@Z");
    qt_icon_null = (IconNullFn)(void *)GetProcAddress(gui, "?isNull@QIcon@@QEBA_NXZ");
    qt_icon_key = (IconKeyFn)(void *)GetProcAddress(gui, "?cacheKey@QIcon@@QEBA_JXZ");
    qt_icon_pixmap = (IconPixmapFn)(void *)GetProcAddress(gui, "?pixmap@QIcon@@QEBA?AVQPixmap@@HHW4Mode@1@W4State@1@@Z");
    qt_pixmap_save = (PixmapSaveFn)(void *)GetProcAddress(gui, "?save@QPixmap@@QEBA_NAEBVQString@@PEBDH@Z");
    qt_from_utf8 = (FromUtf8Fn)(void *)GetProcAddress(core, "?fromUtf8@QString@@SA?AV1@PEBDH@Z");
    qt_icon_dtor = (DtorFn)(void *)GetProcAddress(gui, "??1QIcon@@QEAA@XZ");
    qt_pixmap_dtor = (DtorFn)(void *)GetProcAddress(gui, "??1QPixmap@@UEAA@XZ");
    HMODULE docking = GetModuleHandleW(L"QtitanDocking.dll");
    if (docking) {
        qtn_widget = (PanelWidgetFn)(void *)GetProcAddress(docking, "?widget@DockWidgetPanel@Qtitan@@QEBAPEAVQWidget@@XZ");
        qtn_caption = (PanelCaptionFn)(void *)GetProcAddress(docking, "?caption@DockWidgetPanel@Qtitan@@QEBAAEBVQString@@XZ");
        qtn_active = (PanelActiveFn)(void *)GetProcAddress(docking, "?isActive@DockWidgetPanel@Qtitan@@QEBA_NXZ");
        qtn_manager = (PanelManagerFn)(void *)GetProcAddress(docking, "?dockManager@DockPanelBase@Qtitan@@QEBAPEAVDockPanelManager@2@XZ");
        qtn_add_window = (AddDockWindowFn)(void *)GetProcAddress(docking,
            "?addDockWindow@DockPanelManager@Qtitan@@QEAAPEAVDockWindow@2@PEAVDockPanelBase@2@AEBVQRect@@@Z");
        qtn_script_group = (ScriptGroupFn)(void *)GetProcAddress(docking,
            "?setScriptDockGroupFromPanel@DockPanelManager@Qtitan@@QEAAXPEAVDockDocumentPanel@2@_N@Z");
        qtn_insert_document = (InsertDocumentFn)(void *)GetProcAddress(docking,
            "?insertDocumentPanel@DockPanelManager@Qtitan@@QEAAXPEAVDockDocumentPanel@2@@Z");
        qtn_document_meta = (const void *)GetProcAddress(docking, "?staticMetaObject@DockDocumentPanel@Qtitan@@2UQMetaObject@@B");
        qtn_manager_meta = (const void *)GetProcAddress(docking, "?staticMetaObject@DockPanelManager@Qtitan@@2UQMetaObject@@B");
        qtn_top_window = (TopWindowFn)(void *)GetProcAddress(docking, "?topDockWindow@DockPanelBase@Qtitan@@QEBAPEAVDockWindowBase@2@XZ");
        qtn_activate = (PanelVoidFn)(void *)GetProcAddress(docking, "?activate@DockWidgetPanel@Qtitan@@QEAAXXZ");
        qtn_set_float = (SetFloatFn)(void *)GetProcAddress(docking, "?setFloat@DockWidgetPanel@Qtitan@@QEAAX_N@Z");
        qtn_reacquire = (ManagerVoidFn)(void *)GetProcAddress(docking, "?reacquireScriptDockGroup@DockPanelManager@Qtitan@@QEAAXXZ");
        qtn_insert_group = (ManagerPanelBoolFn)(void *)GetProcAddress(docking,
            "?insertScriptDocumentIntoDockGroup@DockPanelManager@Qtitan@@QEAA_NPEAVDockDocumentPanel@2@@Z");
        qtn_insert_central = (InsertCentralFn)(void *)GetProcAddress(docking,
            "?insertDocumentPanelIntoCentralPanel@DockPanelManager@Qtitan@@QEAA_NPEAVDockDocumentPanel@2@H@Z");
        qtn_panel_list = (PanelListFn)(void *)GetProcAddress(docking,
            "?documentPanelList@DockPanelManager@Qtitan@@QEBA?AV?$QList@PEAVDockDocumentPanel@Qtitan@@@@XZ");
        qtn_close_panel = (ClosePanelFn)(void *)GetProcAddress(docking,
            "?closeDockPanel@DockPanelManager@Qtitan@@QEAAXPEAVDockWidgetPanel@2@@Z");
        qtn_widget_list = (PanelListFn)(void *)GetProcAddress(docking,
            "?widgetPanelList@DockPanelManager@Qtitan@@QEBA?AV?$QList@PEAVDockWidgetPanel@Qtitan@@@@XZ");
        qtn_title_bar = (TitleBarFn)(void *)GetProcAddress(docking, "?titleBar@DockWidgetPanel@Qtitan@@QEBAPEAVQWidget@@XZ");
        qtn_set_allow_docking = (void (*)(void *, char))(void *)GetProcAddress(docking, "?setAllowDocking@DockPanelManager@Qtitan@@QEAAX_N@Z");
        qtn_set_full_drag = (void (*)(void *, char))(void *)GetProcAddress(docking,
            "?setDockPanelFullContentsWhileDraggingShown@DockPanelManager@Qtitan@@QEAAX_N@Z");
        qtn_allowed_areas = (AreasFn)(void *)GetProcAddress(docking,
            "?allowedAreas@DockWidgetPanel@Qtitan@@QEBA?AV?$QFlags@W4DockPanelArea@Qtitan@@@@XZ");
        qtn_set_allowed_areas = (SetAreasFn)(void *)GetProcAddress(docking,
            "?setAllowedAreas@DockWidgetPanel@Qtitan@@QEAAXV?$QFlags@W4DockPanelArea@Qtitan@@@@@Z");
    }
    qt_set_geometry = (SetGeometryFn)(void *)GetProcAddress(widgets, "?setGeometry@QWidget@@QEAAXAEBVQRect@@@Z");
    qt_widget_move = (void (*)(void *, const int *))(void *)GetProcAddress(widgets, "?move@QWidget@@QEAAXAEBVQPoint@@@Z");
    qt_frame_geometry = (int *(*)(const void *, int *))(void *)GetProcAddress(widgets,
            "?frameGeometry@QWidget@@QEBA?AVQRect@@XZ");
    qt_set_min_height = (SetIntFn)(void *)GetProcAddress(widgets, "?setMinimumHeight@QWidget@@QEAAXH@Z");
    qt_widget_layout = (void *(*)(const void *))(void *)GetProcAddress(widgets, "?layout@QWidget@@QEBAPEAVQLayout@@XZ");
    qt_add_strut = (void (*)(void *, int))(void *)GetProcAddress(widgets, "?addStrut@QBoxLayout@@QEAAXH@Z");
    qt_layout_activate = (char (*)(void *))(void *)GetProcAddress(widgets, "?activate@QLayout@@QEAA_NXZ");
    qt_button_meta = (const void *)GetProcAddress(widgets, "?staticMetaObject@QAbstractButton@@2UQMetaObject@@B");
    qt_set_fixed_size = (void (*)(void *, int, int))(void *)GetProcAddress(widgets, "?setFixedSize@QWidget@@QEAAXHH@Z");
    qt_set_icon_size = (void (*)(void *, const int *))(void *)GetProcAddress(widgets, "?setIconSize@QAbstractButton@@QEAAXAEBVQSize@@@Z");
    qt_font_of = (FontOfFn)(void *)GetProcAddress(widgets, "?font@QWidget@@QEBAAEBVQFont@@XZ");
    qt_set_font = (SetFontFn)(void *)GetProcAddress(widgets, "?setFont@QWidget@@QEAAXAEBVQFont@@@Z");
    qt_font_copy = (FontCopyFn)(void *)GetProcAddress(gui, "??0QFont@@QEAA@AEBV0@@Z");
    qt_font_points = (FontPointsFn)(void *)GetProcAddress(gui, "?pointSizeF@QFont@@QEBANXZ");
    qt_font_pixels = (FontPixelsFn)(void *)GetProcAddress(gui, "?pixelSize@QFont@@QEBAHXZ");
    qt_font_set_points = (FontSetPointsFn)(void *)GetProcAddress(gui, "?setPointSizeF@QFont@@QEAAXN@Z");
    qt_font_set_pixels = (SetIntFn)(void *)GetProcAddress(gui, "?setPixelSize@QFont@@QEAAXH@Z");
    qt_font_dtor = (void (*)(void *))(void *)GetProcAddress(gui, "??1QFont@@QEAA@XZ");
    qt_show = (WidgetVoidFn)(void *)GetProcAddress(widgets, "?show@QWidget@@QEAAXXZ");
    qt_hide = (WidgetVoidFn)(void *)GetProcAddress(widgets, "?hide@QWidget@@QEAAXXZ");
    qt_raise = (WidgetVoidFn)(void *)GetProcAddress(widgets, "?raise@QWidget@@QEAAXXZ");
    qt_activate_window = (WidgetVoidFn)(void *)GetProcAddress(widgets, "?activateWindow@QWidget@@QEAAXXZ");
    qt_set_focus = (WidgetVoidFn)(void *)GetProcAddress(widgets, "?setFocus@QWidget@@QEAAXXZ");
    qt_win_id = (WinIdFn)(void *)GetProcAddress(widgets, "?winId@QWidget@@QEBA_KXZ");
    qt_window_of = (WindowOfFn)(void *)GetProcAddress(widgets, "?window@QWidget@@QEBAPEAV1@XZ");
    qt_find_children = (FindChildrenFn)(void *)GetProcAddress(core,
        "?qt_qFindChildren_helper@@YAXPEBVQObject@@AEBVQString@@AEBUQMetaObject@@PEAV?$QList@PEAX@@V?$QFlags@W4FindChildOption@Qt@@@@@Z");
    qt_list_null = (const void *)GetProcAddress(core, "?shared_null@QListData@@2UData@1@B");
    qt_object_meta = (const void *)GetProcAddress(core, "?staticMetaObject@QObject@@2UQMetaObject@@B");
    qt_class_name = (ClassNameFn)(void *)GetProcAddress(core, "?className@QMetaObject@@QEBAPEBDXZ");
    if (qt_class_name) hook_widget_move();
    return qt_find && qt_query && qt_utf16 && qt_string_dtor && qt_focus && qt_parent;
}

static DWORD WINAPI serve(LPVOID unused)
{
    WSADATA wsa;
    done_event = CreateEventW(NULL, TRUE, FALSE, NULL);
    if (WSAStartup(MAKEWORD(2, 2), &wsa) || !resolve() || !done_event) return 1;
    SOCKET listener = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    struct sockaddr_in at = {0};
    at.sin_family = AF_INET;
    at.sin_port = htons(8793);
    at.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    BOOL exclusive = TRUE;
    setsockopt(listener, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, (const char *)&exclusive, sizeof exclusive);
    if (listener == INVALID_SOCKET || bind(listener, (struct sockaddr *)&at, sizeof at) || listen(listener, 4))
        return 1;
    for (;;) {
        SOCKET c = accept(listener, NULL, NULL);
        if (c == INVALID_SOCKET) { Sleep(100); continue; }
        DWORD timeout = 2000;
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, (const char *)&timeout, sizeof timeout);
        char line[512] = {0};
        int got = 0;
        while (got < (int)sizeof line - 1 && recv(c, line + got, 1, 0) == 1 && line[got] != '\n') got++;
        line[got] = 0;
        if (got && line[got - 1] == '\r') line[got - 1] = 0;
        if (request(line)) send(c, out, (int)outlen, 0);
        else send(c, "{}\n", 3, 0);
        closesocket(c);
    }
}

BOOL WINAPI DllMain(HINSTANCE self, DWORD reason, LPVOID unused)
{
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(self);
        /* Once per process, whoever loads it. */
        HANDLE once = CreateMutexW(NULL, TRUE, L"Local\\StudioDroidMenuServer");
        if (once && GetLastError() != ERROR_ALREADY_EXISTS)
            CloseHandle(CreateThread(NULL, 0, serve, NULL, 0, NULL));
    }
    return TRUE;
}
