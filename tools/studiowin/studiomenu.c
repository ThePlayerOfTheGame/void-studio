/*
 * studiomenu.dll: Roblox Studio's Qt menus for the app's native menus (the Plugins bar, and the menus
 * plugins show with PluginMenu:ShowAsync). Loaded into Studio by studiomultitouch-load.exe; Studio's own
 * menu stays out of sight behind the app. The app invokes the matching Qt action or button by accessible ID.
 * Custom widgets without an action can still receive a pointer event.
 *
 * One request per connection on 127.0.0.1:8793 (loopback only), a line answered with one JSON line:
 *   read      the open popup menus, topmost first: {"menus":[{"hwnd":N,"rect":[x,y,w,h],"items":[...]}],
 *             "cursor":[x,y]} (cursor: where a context menu opens, QCursor::pos for PluginMenu:ShowAsync)
 *   menubar   the main window's menu bar: {"items":[...]} (File, Edit, View, Plugins, ...)
 *   invoke HWND ID         Qt button or menu item from the dialog/read response, scoped to that window
 *   click HWND X Y         a left click at screen point X,Y of that menu window (mouse messages posted to it,
 *                          so it works wherever the window is)
 *   clickmenubar NAME      a click on that menu bar item (opens its menu)
 *   focus                  the widget with keyboard focus: {"rect":[x,y,w,h],"role":N,"parents":[[x,y,w,h],...]}
 *                          (Studio's script editor when a script is open: the app shows that area)
 *   dialog W H [XID]       the Studio dialog of about that size (or the one whose X window is XID):
 *                          {"title":..,"rect":..,"client":[x,y,w,h],"text":[..],
 *                          "buttons":[{"name","rect","enabled"}],"checks":[..+"on"]}
 *                          (client: the part Studio draws, without Wine's title bar and frame)
 *   idle 0|1|2             1: Qt is told the application is inactive, as when Studio's window loses the focus,
 *                          which starts Studio's own render throttle (RBX::Studio::RenderThrottler); 0: active
 *                          again. The app sends 1 when nobody has touched the screen for a while. 2: as 1, and
 *                          the monitor is also reported off (Studio then skips every frame; the app sends it only
 *                          while it is off the screen); 0 or 1 report it on again.
 *                          {"ok":b,"monitor":b}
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
 *   qactions TEXT          Qt objects under Studio's windows whose name or action text contains TEXT (any case)
 *   qchecked NAME          the QAction with exactly that objectName, kept for the next ask (no walk over every
 *                          Qt object): {"found":b,"checked":b|null}
 *   qaction NAME           the action with that exact objectName or text pressed, as menupress does (the AI tab
 *                          presses toggleAssistantDockAction: Studio's Assistant is in no menu of the mobile layout)
 *   pluginactions | pluginaction SUFFIX    plugins' own actions (PluginQAction): listed, or one pressed
 *   winfo HWND             debugging: the window's Qt class, size limits and Win32 children
 *   wins                   debugging: every visible top-level window's Win32 style, class, rect, Qt class, role and
 *                          whether it counts as a popup for read/popups (popup_candidate)
 *   assistsize W H        the Assistant's Settings dialog made W x H instead of its fixed 720 x 480 (0: off):
 *                          StudioWidget::setFixedSize is detoured and that one 720 x 480 call rewritten, so the
 *                          Luau page lays itself out to fit the phone (720 x 480 setFixedSize rewritten) {"ok":b}
 *   audience [close]       Studio's Manage Audience window while it is up (mobile: kept away, the app shows the
 *                          page in Android's WebView): {"hwnd":H}, 0 when none; "close" closes it (the page closed)
 *   closewin HWND          that window of Studio's asked to close (WM_CLOSE, as its title bar's x): the app's tab x
 *                          for a settings window without a Close button (Assistant Settings) {"ok":b}
 *   setcolor HWND R G B    the Select Color dialog (QColorDialog) at HWND given that colour, as its own screen picker
 *                          would set it: the app's picker (ColorPicker.java) stands in for Qt's, which needs a mouse
 *                          {"ok":b}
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
#include <stdlib.h>
#include <ctype.h>
#include <string.h>
#include <wchar.h>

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
static ActionsFn qt_widget_actions;
static ActionTextFn qt_action_text;
static ActionBoolFn qt_action_separator, qt_action_enabled, qt_action_checkable, qt_action_checked, qt_action_visible;
static ActionMenuFn qt_action_menu;
static int queue_action(void *action);
typedef void *(*MenuActionGeomFn)(const void *, int *, void *);     /* QMenu::actionGeometry(QAction *) const -> QRect */
typedef void *(*ActionShortcutFn)(const void *, void *);            /* QAction::shortcut() const -> QKeySequence */
typedef void *(*KeySeqToStringFn)(const void *, void *, int);       /* QKeySequence::toString(SequenceFormat) const -> QString */
static MenuActionGeomFn qt_menu_action_geom;
static ActionShortcutFn qt_action_shortcut;
static KeySeqToStringFn qt_keyseq_tostring;
static DtorFn qt_keyseq_dtor;
/* QWidgetAction items (e.g. Output's All Messages / All Contexts / ... filter menus): their QAction::text() is empty
   and their label + checked state live on the embedded QWidget (QCheckBox / QLabel / custom widget). */
static ActionMenuFn qt_widget_action_default;             /* QWidgetAction::defaultWidget() const */
static ActionsFn qt_widget_action_created;                /* QWidgetAction::createdWidgets() const -> QList<QWidget *> */
static ActionTextFn qt_button_text, qt_label_text;        /* QAbstractButton::text(), QLabel::text() */
static ActionBoolFn qt_button_checkable, qt_button_checked, qt_widget_enabled;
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
static PanelWidgetFn qtn_widget_of;
/* A dock panel's widget: Qtitan's widget(), or the panel itself when it has none set (Team Create's chat panel is
   a DockWidgetPanel whose content is its own child, not a widget() of it). */
static void *qtn_widget(void *panel)
{
    void *w = panel && qtn_widget_of ? qtn_widget_of(panel) : NULL;
    if (!w && panel) {
        void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)panel)[1]);
        if (cast(panel, "QWidget")) w = panel;
    }
    return w;
}
static PanelCaptionFn qtn_caption;
static PanelActiveFn qtn_active;
static PanelManagerFn qtn_manager;
static AddDockWindowFn qtn_add_window;
/* DockPanelManager::insertDockPanel(panel, area, target): PANEL docked against TARGET, in TARGET's window. */
static void (*qtn_insert_panel)(void *, void *, int, void *);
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
static SetIntFn qt_set_min_height, qt_font_set_pixels, qt_set_max_height;
static int (*qt_min_w)(const void *), (*qt_min_h)(const void *), (*qt_max_w)(const void *), (*qt_max_h)(const void *);
static SetIntFn qt_splitter_orient;                      /* QSplitter::setOrientation(Qt::Orientation) */
static void *(*qt_table_vheader)(const void *);          /* QTableView::verticalHeader() const */
static int (*qt_table_rows)(const void *);               /* QTableWidget::rowCount() const */
static SetIntFn qt_default_section;                      /* QHeaderView::setDefaultSectionSize(int) */
static void *(*qt_tree_header)(const void *);            /* QTreeView::header() const */
static void (*qt_section_mode)(void *, int, int);        /* QHeaderView::setSectionResizeMode(int, ResizeMode) */
static void (*qt_set_column_width)(void *, int, int);   /* QTreeView::setColumnWidth(int column, int width) */
static SetIntFn qt_set_modality;                         /* QWidget::setWindowModality(Qt::WindowModality) */
static void *(*qt_window_handle)(const void *);          /* QWidget::windowHandle() const */
static void (*qt_hide_modal)(void *);                    /* QGuiApplicationPrivate::hideModalWindow(QWindow *) */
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
static const void *qt_widget_meta;                 /* QWidget::staticMetaObject */
/* Pixel scrolling of a dialog's list under a finger ("scrollby"). */
static SetIntFn qt_plain_zoom, qt_text_zoom;
static int *(*qt_cursor_rect)(const void *, int *);
static void *(*qt_viewport)(const void *);
static int *(*qt_map_to_global)(const void *, int *, const int *);
static void *(*qt_hscrollbar)(const void *);
static void *(*qt_vscrollbar)(const void *);       /* QAbstractScrollArea::verticalScrollBar() const */
static int (*qt_slider_value)(const void *);       /* QAbstractSlider::value() const */
static int (*qt_slider_min)(const void *);
static int (*qt_slider_max)(const void *);
static void (*qt_slider_set)(void *, int);         /* QAbstractSlider::setValue(int) */
static void (*qt_set_vscroll_mode)(void *, int);   /* QAbstractItemView::setVerticalScrollMode(ScrollMode) */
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
/* A dialog made readable on a phone ("dialogscale"): its own style sheet given a larger font, then sized to fit. */
static void (*qt_set_style_sheet)(void *, const void *);       /* QWidget::setStyleSheet(const QString &) */
static void *(*qt_style_sheet)(const void *, void *);          /* QWidget::styleSheet() const -> QString */
static WidgetVoidFn qt_adjust_size;                           /* QWidget::adjustSize() */
static void (*qt_widget_resize)(void *, const int *);          /* QWidget::resize(const QSize &) */
static HWND scaled_dialogs[16];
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
typedef struct { double x, y; } QPointF;
typedef void (*MouseEventCtorFn)(void *, int, const QPointF *, const QPointF *, const QPointF *, int, int, int);
typedef void (*MouseEventDtorFn)(void *);
static MouseEventCtorFn qt_mouse_ctor;
static MouseEventDtorFn qt_mouse_dtor;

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

/* S as JSON string contents (no quotes), "&" left out (Qt's mnemonic marker). */
static void emit_utf16_body(const unsigned short *s)
{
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
}

static void emit_utf16(const unsigned short *s)
{
    emit("\"");
    emit_utf16_body(s);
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
static void (*qt_list_dispose)(void *);   /* static QListData::dispose(Data *) */

/* What ~QList<T *> does: a list Qt returned by value (actions(), the panel lists, findChildren's) is ours to let go of.
   Its storage came from Qt's allocator, so Qt frees it. Never left: every request leaked one per call inside Studio.
   ref -1 is the static shared_null (never freed), 0 an unsharable list (freed), else a share count. */
static void list_release(void *data)
{
    ListData *list = (ListData *)data;
    if (!list || list == (const ListData *)qt_list_null || !qt_list_dispose) return;
    LONG ref = *(volatile LONG *)&list->ref;
    if (ref == -1) return;
    if (ref == 0 || InterlockedDecrement((volatile LONG *)&list->ref) == 0) qt_list_dispose(list);
}
static void *iface_of(HWND hwnd);
static void *find_menubar(void *root);
static HWND main_window;

static int list_actions(const void *widget, void **out, int max)
{
    ListData *list = (ListData *)qt_list_null;
    qt_widget_actions(widget, &list);   /* returned by value: through a hidden pointer after this */
    int n = 0;
    for (int k = list->begin; k < list->end && n < max; k++) out[n++] = list->array[k];
    list_release(list);
    return n;
}

static void *action_at(const void *menu, int index)
{
    void *actions[256];
    int n = list_actions(menu, actions, 256);
    return index >= 0 && index < n ? actions[index] : NULL;
}

/* A plugin toolbar button's own action (PluginQAction, a child of Studio's main window, named
   "<plugin>_<toolbar>_<button>"): PluginToolbarButton:SetActive checks it. The Plugins menu's item for the button is
   another action, never checkable: the app's Plugins tab showed every button as a plain one (a toggle such as the touch
   plugin's Touch UI looked off while on). */
static void *(*qt_object_name)(const void *, void *);   /* QObject::objectName() const (QString by value) */
static const void *qt_null_string;                      /* QArrayData::shared_null: a null QString */
static void *plugin_actions[512];
static int nplugin_actions;

static void collect_plugin_actions(void)
{
    nplugin_actions = 0;
    void *root = main_window && qt_find ? qt_find((uintptr_t)main_window) : NULL;
    if (!root || !qt_find_children || !qt_object_meta || !qt_object_name || !qt_null_string) return;
    /* A null name matches every object (an empty one only those without an objectName). */
    const void *name = qt_null_string;
    ListData *list = (ListData *)qt_list_null;
    qt_find_children(root, &name, qt_object_meta, &list, 1 /* Qt::FindChildrenRecursively */);
    for (int k = list->begin; k < list->end && nplugin_actions < 512; k++) {
        void *o = list->array[k];
        void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)o)[1]);   /* qt_metacast */
        if (cast(o, "PluginQAction")) plugin_actions[nplugin_actions++] = o;
    }
    list_release(list);
}

/* The button BUTTON of the toolbar TOOLBAR (UTF-16): -1 when it is not a toggle, else whether it is on. */
static int plugin_active(const unsigned short *toolbar, const unsigned short *button)
{
    unsigned short tail[256];
    int n = 0;
    tail[n++] = '_';
    for (const unsigned short *c = toolbar; c && *c && n < 250; c++) tail[n++] = *c;
    tail[n++] = '_';
    for (const unsigned short *c = button; c && *c && n < 255; c++) tail[n++] = *c;
    for (int i = 0; i < nplugin_actions; i++) {
        void *name = NULL;
        qt_object_name(plugin_actions[i], &name);
        const unsigned short *s = qt_utf16(&name);
        int len = 0;
        while (s && s[len]) len++;
        int match = len >= n && !memcmp(s + len - n, tail, n * sizeof *tail);
        qt_string_dtor(&name);
        if (match)
            return qt_action_checkable && qt_action_checked && qt_action_checkable(plugin_actions[i])
                ? qt_action_checked(plugin_actions[i]) != 0 : -1;
    }
    return -1;
}

/* Newer Studio has no Plugins menu: no Qt menu bar at all (its File menu is a built-in plugin's), so "pluginsmenu" found
   nothing and the app's Plugins tab said "No plugins" (emulator and POCO, 2026-12-12). The toolbars are read from their
   buttons' own actions instead, named "<plugin>_<toolbar>_<button>": the plugin "cloud_ID" or "user_FILE" (a file
   name can hold "_": up to its extension then). A name with no toolbar part is a plugin's menu action
   (CreatePluginAction), not a button. TOOLBAR gets the toolbar's span of NAME. */
static int same_prefix(const unsigned short *s, const char *prefix)
{
    for (; *prefix; s++, prefix++)
        if (!s || *s != (unsigned char)*prefix) return 0;
    return 1;
}

static int toolbar_of(const unsigned short *name, int *from, int *to)
{
    int len = 0;
    while (name && name[len]) len++;
    int start = -1;
    static const char *const exts[] = {".lua_", ".luau_", ".rbxm_", ".rbxmx_"};
    if (len > 6 && same_prefix(name, "cloud_")) {
        int i = 6;
        while (i < len && name[i] >= '0' && name[i] <= '9') i++;
        if (i > 6 && i < len && name[i] == '_') start = i + 1;
    } else if (len > 5 && same_prefix(name, "user_")) {
        for (int k = 5; k < len && start < 0; k++)
            for (unsigned e = 0; e < sizeof exts / sizeof *exts && start < 0; e++)
                if (same_prefix(name + k, exts[e])) start = k + (int)strlen(exts[e]);
        if (start < 0) {
            int i = 5;
            while (i < len && name[i] != '_') i++;
            if (i < len) start = i + 1;
        }
    }
    if (start < 0) return 0;
    int i = start;
    while (i < len && name[i] != '_') i++;
    if (i >= len || i == start) return 0;
    *from = start;
    *to = i;
    return 1;
}

/* NAME as UTF-8, "&" left out as emit_utf16 leaves it out (the app sends back what it was given). */
static int utf8_name(const unsigned short *s, char *out, int size)
{
    int n = 0;
    for (; s && *s && n < size - 5; s++) {
        unsigned c = *s;
        if (c >= 0xd800 && c <= 0xdbff && s[1] >= 0xdc00 && s[1] <= 0xdfff) {
            c = 0x10000 + ((c - 0xd800) << 10) + (s[1] - 0xdc00);
            s++;
        }
        if (c == '&') continue;
        if (c < 0x20) c = '?';   /* (a path is sent back on one line: Moon Animator's names hold newlines) */
        if (c < 0x80) out[n++] = (char)c;
        else if (c < 0x800) { out[n++] = (char)(0xc0 | c >> 6); out[n++] = (char)(0x80 | (c & 63)); }
        else if (c < 0x10000) { out[n++] = (char)(0xe0 | c >> 12); out[n++] = (char)(0x80 | (c >> 6 & 63)); out[n++] = (char)(0x80 | (c & 63)); }
        else { out[n++] = (char)(0xf0 | c >> 18); out[n++] = (char)(0x80 | (c >> 12 & 63)); out[n++] = (char)(0x80 | (c >> 6 & 63)); out[n++] = (char)(0x80 | (c & 63)); }
    }
    out[n] = 0;
    return n;
}

/* "pluginsmenu" without a Plugins menu: each toolbar a submenu of its buttons, then Manage Plugins and Plugins Folder
   (the app's own: a panel tab and its file list), in the menu's shape. A button's path is "=" and its action's name,
   for "pluginpress". */
static void emit_plugin_toolbars(void)
{
    collect_plugin_actions();
    static char done[512];
    memset(done, 0, sizeof done);
    int bars = 0;
    emit("{\"items\":[");
    for (int i = 0; i < nplugin_actions; i++) {
        if (done[i]) continue;
        done[i] = 1;
        void *name = NULL;
        qt_object_name(plugin_actions[i], &name);
        const unsigned short *s = qt_utf16(&name);
        int from = 0, to = 0;
        if (!toolbar_of(s, &from, &to)) {
            qt_string_dtor(&name);
            continue;
        }
        unsigned short bar[128];
        int bn = to - from < 127 ? to - from : 127;
        memcpy(bar, s + from, bn * sizeof *bar);
        bar[bn] = 0;
        qt_string_dtor(&name);
        emit("%s{\"name\":", bars ? "," : "");
        emit_utf16(bar);
        emit(",\"path\":\"t%d\",\"enabled\":true,\"submenu\":true,\"items\":[", bars++);
        int shown = 0;
        for (int j = i; j < nplugin_actions; j++) {
            void *a = plugin_actions[j], *other = NULL;
            qt_object_name(a, &other);
            const unsigned short *o = qt_utf16(&other);
            int f = 0, t = 0;
            int same = (j == i || !done[j]) && toolbar_of(o, &f, &t) && t - f == bn
                && !memcmp(o + f, bar, bn * sizeof *bar);
            if (same && (!qt_action_visible || qt_action_visible(a))) {
                done[j] = 1;
                void *text = NULL;
                qt_action_text(a, &text);
                unsigned short label[256];
                int ln = 0;
                /* One line (Moon Animator's "Moon\nAnimator\n------------"), no padding or rule at its end. */
                for (const unsigned short *c = qt_utf16(&text); c && *c && ln < 255; c++)
                    if (*c >= 0x20) label[ln++] = *c;
                    else if (ln && label[ln - 1] != ' ') label[ln++] = ' ';
                while (ln > 0 && (label[ln - 1] == ' ' || label[ln - 1] == '-')) ln--;
                label[ln] = 0;
                qt_string_dtor(&text);
                emit("%s{\"name\":", shown++ ? "," : "");
                emit_utf16(ln ? label : bar);   /* an icon-only button goes by its toolbar's name */
                char path[512];
                utf8_name(o, path, sizeof path);
                emit(",\"path\":\"=");
                for (const char *c = path; *c; c++) emit(*c == '"' || *c == '\\' ? "\\%c" : "%c", *c);
                emit("\",\"enabled\":%s", qt_action_enabled && !qt_action_enabled(a) ? "false" : "true");
                if (qt_action_checkable && qt_action_checked && qt_action_checkable(a))
                    emit(",\"checked\":%s", qt_action_checked(a) ? "true" : "false");
                emit_action_icon(a);
                emit("}");
            } else if (same) {
                done[j] = 1;
            }
            qt_string_dtor(&other);
        }
        emit("]}");
    }
    emit("%s{\"name\":\"Manage Plugins\",\"path\":\"\",\"enabled\":true}", bars ? "," : "");
    emit(",{\"name\":\"Plugins Folder\",\"path\":\"\",\"enabled\":true}]}\n");
}

/* "pluginpress =NAME": the plugin action of that name (emit_plugin_toolbars' path) triggered. */
static int press_plugin_named(const char *want)
{
    collect_plugin_actions();
    void *found = NULL;
    char got[512];
    for (int i = 0; i < nplugin_actions && !found; i++) {
        void *name = NULL;
        qt_object_name(plugin_actions[i], &name);
        utf8_name(qt_utf16(&name), got, sizeof got);
        if (!strcmp(got, want)) found = plugin_actions[i];
        qt_string_dtor(&name);
    }
    return queue_action(found);
}

/* MENU's actions as JSON items; PARENT the index of MENU's own action in the Plugins menu (-1: it is that), TOOLBAR its
   text (UTF-16; a plugin's toolbar). */
static void emit_actions(const void *menu, int parent, const unsigned short *toolbar)
{
    void *actions[256];
    int n = list_actions(menu, actions, 256), shown = 0;
    if (parent < 0) collect_plugin_actions();
    for (int i = 0; i < n; i++) {
        void *a = actions[i];
        if (qt_action_separator && qt_action_separator(a)) continue;
        if (qt_action_visible && !qt_action_visible(a)) continue;   /* (Save as Local Plugin... out of a place) */
        void *text = NULL;
        qt_action_text(a, &text);
        emit("%s{\"name\":", shown++ ? "," : "");
        emit_utf16(qt_utf16(&text));
        int active = parent >= 0 && !(qt_action_checkable && qt_action_checkable(a))
            ? plugin_active(toolbar, qt_utf16(&text)) : -1;
        if (parent < 0) emit(",\"path\":\"%d\"", i); else emit(",\"path\":\"%d/%d\"", parent, i);
        emit(",\"enabled\":%s", qt_action_enabled && !qt_action_enabled(a) ? "false" : "true");
        if (qt_action_checkable && qt_action_checkable(a))
            emit(",\"checked\":%s", qt_action_checked && qt_action_checked(a) ? "true" : "false");
        else if (active >= 0)
            emit(",\"checked\":%s", active ? "true" : "false");
        emit_action_icon(a);
        void *sub = qt_action_menu(a);
        if (sub && parent < 0) {
            int away[2] = {5000, 0};   /* QPoint */
            if (qt_menu_popup && qt_hide) qt_menu_popup(sub, away, NULL);
            else if (qt_menu_about_to_show) qt_menu_about_to_show(sub);
            emit(",\"submenu\":true,\"items\":[");
            emit_actions(sub, i, qt_utf16(&text));
            emit("]");
            if (qt_menu_popup && qt_hide) qt_hide(sub);
        }
        qt_string_dtor(&text);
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

/* Queue slots on the receiver's own Qt event loop. Each request owns its delivery and
   Qt cancels it if the receiver dies before it runs (e.g. a menu closed meanwhile). */
static void (*qt_single_shot)(int, const void *, const char *);
static unsigned (*qt_access_id)(void *);
static void *(*qt_access_by_id)(unsigned);
static void (*qt_menu_active)(void *, void *);

static int queue_action(void *action)
{
    if (!action || !qt_single_shot || (qt_action_enabled && !qt_action_enabled(action))) return 0;
    qt_single_shot(0, action, "1trigger()");
    return 1;
}

/* A click let go in a popup (Explorer's Insert Object list): after it is handled, was it on the text field with the
   focus (the list's "Search object"; it has the focus from the first, so a click elsewhere in the list is not)?
   Counted in "popups": the app brings up Android's keyboard. */
#define DEFERRED_CLICK 0x5d4
static int text_taps;
static POINT click_at;

enum { ROLE_STATICTEXT = 0x29, ROLE_EDITABLETEXT = 0x2A, ROLE_PUSHBUTTON = 0x2B, ROLE_CHECKBOX = 0x2C,
       ROLE_RADIOBUTTON = 0x2D, ST_INVISIBLE = 17 };

/* Embedded widget of a QWidgetAction (defaultWidget, else its created widget in MENU_WIDGET), or NULL. */
static void *widget_action_widget(void *action, void *menu_widget)
{
    if (!action) return NULL;
    void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)action)[1]);
    if (!cast(action, "QWidgetAction")) return NULL;
    void *w = qt_widget_action_default ? qt_widget_action_default(action) : NULL;
    if (w) return w;
    if (qt_widget_action_created && qt_list_null) {
        ListData *list = (ListData *)qt_list_null;
        qt_widget_action_created(action, &list);
        for (int k = list->begin; k < list->end; k++) {
            void *cw = list->array[k];
            if (!cw) continue;
            if (!w) w = cw;
            if (menu_widget && qt_window_of && qt_window_of(cw) == menu_widget) { w = cw; break; }
        }
        list_release(list);
    }
    return w;
}

/* Fallback when an empty-named menu item has no QWidgetAction object: find the child QWidget of MENU_WIDGET
   whose accessible rectangle contains the center of R. */
static void *menu_widget_at(void *menu_widget, const int r[4])
{
    if (!menu_widget || !qt_find_children || !qt_widget_meta || !qt_null_string || !qt_query) return NULL;
    int cx = (r[0] + r[2]) / 2, cy = (r[1] + r[3]) / 2;
    const void *any = qt_null_string;
    ListData *list = (ListData *)qt_list_null;
    qt_find_children(menu_widget, &any, qt_widget_meta, &list, 1 /* Qt::FindChildrenRecursively */);
    void *best = NULL;
    long best_area = 0;
    for (int k = list->begin; k < list->end; k++) {
        void *w = list->array[k];
        void *wi = qt_query(w);
        if (!wi) continue;
        int wr[4] = {0};
        VCALL(wi, V_RECT, RectFn)(wi, wr);
        long area = (long)(wr[2] - wr[0] + 1) * (wr[3] - wr[1] + 1);
        if (area <= 0 || cx < wr[0] || cx > wr[2] || cy < wr[1] || cy > wr[3]) continue;
        if (!best || area > best_area) { best = w; best_area = area; }
    }
    list_release(list);
    return best;
}

static void inspect_widget_one(void *o, void **out_name, int *out_checkable, int *out_checked, int *out_enabled)
{
    void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)o)[1]);
    if (cast(o, "QAbstractButton")) {
        if (qt_button_checkable && qt_button_checkable(o)) {
            *out_checkable = 1;
            *out_checked = qt_button_checked && qt_button_checked(o) ? 1 : 0;
            if (qt_widget_enabled && !qt_widget_enabled(o)) *out_enabled = 0;
        }
        if (!*out_name && qt_button_text) {
            void *t = NULL;
            qt_button_text(o, &t);
            const unsigned short *s = qt_utf16(&t);
            if (s && *s) *out_name = t; else qt_string_dtor(&t);
        }
    } else if (cast(o, "QLabel")) {
        if (!*out_name && qt_label_text) {
            void *t = NULL;
            qt_label_text(o, &t);
            const unsigned short *s = qt_utf16(&t);
            if (s && *s) *out_name = t; else qt_string_dtor(&t);
        }
    }
    if ((!*out_name || !*out_checkable) && qt_query) {
        void *wi = qt_query(o);
        if (wi) {
            int wrole = VCALL(wi, V_ROLE, RoleFn)(wi);
            uint64_t wst = 0;
            VCALL(wi, V_STATE, StateFn)(wi, &wst);
            if (!*out_checkable && (wrole == ROLE_CHECKBOX || wrole == ROLE_RADIOBUTTON || (wst >> ST_CHECKABLE & 1))) {
                *out_checkable = 1;
                *out_checked = (wst >> ST_CHECKED & 1) ? 1 : 0;
            }
            if (!*out_name) {
                void *t = NULL;
                VCALL(wi, V_TEXT, TextFn)(wi, &t, 0 /* QAccessible::Name */);
                const unsigned short *s = qt_utf16(&t);
                if (!s || !*s) {
                    qt_string_dtor(&t);
                    t = NULL;
                    VCALL(wi, V_TEXT, TextFn)(wi, &t, 2 /* QAccessible::Value */);
                    s = qt_utf16(&t);
                }
                if (s && *s) *out_name = t; else qt_string_dtor(&t);
            }
        }
    }
}

/* Read label, checkable/checked and enabled state from a QWidgetAction's widget (and its child widgets). */
static void inspect_widget_item(void *widget, void **out_name, int *out_checkable, int *out_checked, int *out_enabled)
{
    *out_name = NULL;
    *out_checkable = 0;
    *out_checked = 0;
    *out_enabled = !qt_widget_enabled || qt_widget_enabled(widget) ? 1 : 0;
    inspect_widget_one(widget, out_name, out_checkable, out_checked, out_enabled);
    if (!qt_find_children || !qt_widget_meta || !qt_null_string) return;
    const void *any = qt_null_string;
    ListData *list = (ListData *)qt_list_null;
    qt_find_children(widget, &any, qt_widget_meta, &list, 1 /* Qt::FindChildrenRecursively */);
    for (int k = list->begin; k < list->end && (!*out_name || !*out_checkable); k++)
        inspect_widget_one(list->array[k], out_name, out_checkable, out_checked, out_enabled);
    list_release(list);
}

/* Safe QObject::qt_metacast check (vtable slot 1 in Qt 5 MSVC x64). */
static void *qt_metacast_obj(void *obj, const char *cls)
{
    if (!obj) return NULL;
    void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)obj)[1]);
    return cast(obj, cls);
}

/* One child of a menu or menu bar as JSON; returns 0 if it is neither an item nor a separator. */
/* Only advertise controls we can invoke. Custom-drawn items retain their pointer path. */
static void emit_control_id(void *iface)
{
    if (qt_access_id && qt_access_by_id && qt_single_shot) {
        unsigned id = qt_access_id(iface);
        if (id) emit(",\"control\":%u", id);
    }
}

static int emit_item(void *item, int first, void *menu_widget, const RECT *menu_rect)
{
    int role = VCALL(item, V_ROLE, RoleFn)(item);
    if (role != ROLE_MENUITEM && role != ROLE_SEPARATOR) return 0;
    void *raw_obj = VCALL(item, V_OBJECT, ObjectFn)(item);
    void *action = qt_metacast_obj(raw_obj, "QAction");
    if (action && qt_action_visible && !qt_action_visible(action)) return 0;
    int r[4] = {0, 0, -1, -1};   /* QRect: x1, y1, x2, y2 (inclusive) */
    VCALL(item, V_RECT, RectFn)(item, r);
    if ((r[2] < r[0] || r[3] < r[1]) && menu_widget && menu_rect && action && qt_menu_action_geom
            && qt_metacast_obj(menu_widget, "QMenu")) {
        int gr[4] = {0, 0, -1, -1};
        qt_menu_action_geom(menu_widget, gr, action);
        if (gr[2] >= gr[0] && gr[3] >= gr[1]) {
            r[0] = (int)menu_rect->left + gr[0];
            r[1] = (int)menu_rect->top + gr[1];
            r[2] = (int)menu_rect->left + gr[2];
            r[3] = (int)menu_rect->top + gr[3];
        }
    }
    if (!first) emit(",");
    if (role == ROLE_SEPARATOR) {
        emit("{\"separator\":true,\"rect\":[%d,%d,%d,%d]}", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1);
        return 1;
    }
    uint64_t state = 0;
    VCALL(item, V_STATE, StateFn)(item, &state);
    void *name = NULL;   /* QString (one pointer) */
    VCALL(item, V_TEXT, TextFn)(item, &name, 0 /* QAccessible::Name */);
    int enabled = !(state >> ST_DISABLED & 1);
    int checkable = (state >> ST_CHECKABLE & 1) != 0;
    int checked = (state >> ST_CHECKED & 1) != 0;
    int from_widget = 0;
    const unsigned short *text = qt_utf16(&name);
    if (!text || !*text) {
        void *w = widget_action_widget(action, menu_widget);
        if (!w && menu_widget) w = menu_widget_at(menu_widget, r);
        if (w) {
            from_widget = 1;
            void *wname = NULL;
            int wcheckable = 0, wchecked = 0, wenabled = 1;
            inspect_widget_item(w, &wname, &wcheckable, &wchecked, &wenabled);
            if (wname) {
                qt_string_dtor(&name);
                name = wname;
            }
            if (wcheckable) { checkable = 1; checked = wchecked; }
            if (!wenabled) enabled = 0;
        }
    }
    emit("{\"name\":");
    emit_utf16(qt_utf16(&name));
    qt_string_dtor(&name);
    emit(",\"rect\":[%d,%d,%d,%d],\"enabled\":%s", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1,
         enabled ? "true" : "false");
    if (checkable) emit(",\"checked\":%s", checked ? "true" : "false");
    if (action && qt_metacast_obj(menu_widget, "QMenu") &&
            (!qt_metacast_obj(action, "QWidgetAction") ||
             qt_metacast_obj(widget_action_widget(action, menu_widget), "QAbstractButton")))
        emit_control_id(item);
    if (from_widget) emit(",\"widget\":true");
    if (state >> ST_HASPOPUP & 1 || VCALL(item, V_CHILDCOUNT, CountFn)(item) > 0) emit(",\"submenu\":true");
    if (action && qt_action_shortcut && qt_keyseq_tostring && qt_keyseq_dtor) {
        void *ks[2] = {0};
        qt_action_shortcut(action, ks);
        void *sc = NULL;
        qt_keyseq_tostring(ks, &sc, 0 /* QKeySequence::NativeText */);
        const unsigned short *sct = qt_utf16(&sc);
        if (sct && *sct) {
            emit(",\"shortcut\":");
            emit_utf16(sct);
        }
        qt_string_dtor(&sc);
        qt_keyseq_dtor(ks);
    }
    emit_icon(item);
    emit("}");
    return 1;
}

static int emit_children(void *iface, const RECT *menu_rect)
{
    void *menu_widget = VCALL(iface, V_OBJECT, ObjectFn)(iface);
    int n = VCALL(iface, V_CHILDCOUNT, CountFn)(iface), shown = 0;
    for (int i = 0; i < n && i < 500; i++) {
        void *child = VCALL(iface, V_CHILD, ChildFn)(iface, i);
        if (child) shown += emit_item(child, shown == 0, menu_widget, menu_rect);
    }
    return shown;
}

/*
 * A dialog's texts, buttons or checkboxes, in tree order. UI Automation under Wine reads Studio's
 * QMessageBox ("Save changes?") as an empty tree; Qt's own interface has its labels and buttons.
 */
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
                    if (qt_metacast_obj(VCALL(c, V_OBJECT, ObjectFn)(c), "QAbstractButton"))
                        emit_control_id(c);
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
static int main_named;   /* main_window was found by its title */

static BOOL CALLBACK collect(HWND hwnd, LPARAM unused)
{
    DWORD pid = 0;
    RECT r;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != GetCurrentProcessId() || !IsWindowVisible(hwnd) || !GetWindowRect(hwnd, &r)) return TRUE;
    long area = (long)(r.right - r.left) * (r.bottom - r.top);
    /* Studio's own window by its title first: with the phone on its side a window shown as a tab (Beta Features) is
       larger than Studio's, and taken for it nothing could read or fit that window any more. */
    /* A place's title before the start page's, and never a window with an owner: Studio Settings is titled just
       "Roblox Studio" too, and made the size of the app's whole tab on a phone on its side it was larger than Studio's
       window and taken for it (its reads skipped as the main window's, the tab left empty, 2026-12-12). */
    WCHAR title[260] = {0};
    GetWindowTextW(hwnd, title, 260);
    int named = wcsstr(title, L" - Roblox Studio") != NULL ? 2
              : !wcscmp(title, L"Roblox Studio") && !GetWindow(hwnd, GW_OWNER) ? 1 : 0;
    if (named > main_named || (named == main_named && area > main_area)) { main_area = area; main_named = named; main_window = hwnd; }
    if (nwindows < 64) windows[nwindows++] = hwnd;
    return TRUE;
}

/* windows[] was filled for the request being answered (find_windows); commands that never look at it don't. */
static int windows_fresh;

static void find_windows(void)
{
    nwindows = 0;
    main_window = NULL;
    main_area = 0; main_named = 0;
    EnumWindows(collect, 0);
    windows_fresh = 1;
}

/* The main window found last time, while it is still there: Studio's own, by its title (the one collect prefers).
   Walking every top-level window twice per request (here and again on the UI thread) was most of a quick request. */
static int main_window_kept(void)
{
    DWORD pid = 0;
    if (!main_window || !main_named || !IsWindow(main_window) || !IsWindowVisible(main_window)) return 0;
    GetWindowThreadProcessId(main_window, &pid);
    return pid == GetCurrentProcessId();
}



static HWND cached_manager_win;
static void *cached_manager_root;
static void *cached_manager;

/* The main window's DockPanelManager: a QObject child of it (Qt's findChildren). Cached while main_window and
 * its QWidget stay the same so floaters/park_tool_windows don't walk Studio's entire QObject tree every second. */
static void *panel_manager(void)
{
    void *root = main_window ? qt_find((uintptr_t)main_window) : NULL;
    if (!root || !qtn_manager_meta || !qt_find_children || !qt_list_null || !qt_from_utf8) return NULL;
    if (cached_manager && main_window == cached_manager_win && root == cached_manager_root && IsWindow(main_window))
        return cached_manager;
    void *name = NULL;
    qt_from_utf8(&name, "", 0);
    ListData *list = (ListData *)qt_list_null;
    qt_find_children(root, &name, qtn_manager_meta, &list, 1 /* Qt::FindChildrenRecursively */);
    qt_string_dtor(&name);
    void *manager = list->end > list->begin ? list->array[list->begin] : NULL;
    list_release(list);
    if (manager) {
        cached_manager_win = main_window;
        cached_manager_root = root;
        cached_manager = manager;
    }
    return manager;
}

/* Studio's document panels (the place and each open script), from the manager. The panels are not QObject
 * children of any window, so findChildren from the windows found none. */
static PanelListFn qtn_widget_list;
typedef void (*ClosePanelFn)(void *, void *);   /* DockPanelManager::closeDockPanel(DockWidgetPanel *) */
static ClosePanelFn qtn_close_panel;   /* DockPanelManager::widgetPanelList() const: the tool panels */

static int panel_list(PanelListFn fn, void **found, int max)
{
    void *manager = panel_manager();
    if (!manager || !fn || !qtn_widget_of) return 0;
    ListData *list = (ListData *)qt_list_null;
    fn(manager, &list);   /* returned by value: through a hidden pointer after this */
    int n = 0;
    for (int k = list->begin; k < list->end && n < max; k++) found[n++] = list->array[k];
    list_release(list);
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

/* Its window is not the W x H it was made for (more than Wine's frame apart): a window Studio restored from its
   saved layout keeps that layout's size when floated into, so a panel the app showed before the first park came
   out at an old size (Properties 364 x 615 for 424 x 616) and park, going by the size asked for, left it so. */
static int window_off_size(HWND hwnd, int w, int h)
{
    RECT at;
    if (!hwnd || w <= 100 || h <= 100 || !GetWindowRect(hwnd, &at) || at.left >= AWAY_X - 100) return 0;
    /* (The width only: Qt may hold the height above what was asked, Properties' minimum, and a remake would not
       change that but repeat at every park.) */
    return abs((at.right - at.left) - w) > 12;
}

/* Only resize an independent dock in place. A combined window has to
   go through the normal split/float path to avoid moving its other panel. */
static int single_dock(void **panels, int count, void *panel, void *own)
{
    for (int i = 0; i < count; i++) {
        if (panels[i] == panel) continue;
        void *other = qtn_widget(panels[i]);
        if (other && qt_window_of(other) == own) return 0;
    }
    return 1;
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

/* The first QObject under Studio's windows whose objectName is exactly ASCII NAME, or NULL. */
static void *object_named(const char *want)
{
    size_t wn = strlen(want);
    void *found = NULL;
    for (int w = 0; w < nwindows && !found && wn && qt_find && qt_find_children && qt_object_meta && qt_object_name
            && qt_null_string; w++) {
        void *root = qt_find((uintptr_t)windows[w]);
        if (!root) continue;
        const void *any = qt_null_string;
        ListData *objs = (ListData *)qt_list_null;
        qt_find_children(root, &any, qt_object_meta, &objs, 1 /* Qt::FindChildrenRecursively */);
        for (int k = objs->begin; k < objs->end && !found; k++) {
            void *name = NULL;
            qt_object_name(objs->array[k], &name);
            const unsigned short *s = qt_utf16(&name);
            size_t i = 0;
            while (s && i < wn && s[i] == (unsigned char)want[i]) i++;
            if (s && i == wn && s[wn] == 0) found = objs->array[k];
            qt_string_dtor(&name);
        }
        list_release(objs);
    }
    return found;
}

/* qchecked NAME: one QAction found by its exact objectName and kept, with a Qt weak reference to it (what QPointer
   holds: QtSharedPointer::ExternalRefCountData, {weakref, strongref}; strongref drops to 0 when the object is
   destroyed), so the next ask is one look instead of a walk over every QObject under Studio's windows. The app asks
   for the Comments panel's addAnnotationAction twice a second. */
typedef struct { volatile LONG weakref, strongref; } WeakRef;
static WeakRef *(*qt_weak_ref)(const void *);   /* ExternalRefCountData::getAndRef(const QObject *) */
static void *kept_action;
static WeakRef *kept_action_ref;
static char kept_action_name[128];

static void *action_named(const char *want)
{
    if (kept_action && kept_action_ref && kept_action_ref->strongref != 0 && !strcmp(kept_action_name, want))
        return kept_action;
    if (kept_action_ref) {
        /* (Destroyed or another name: the reference is dropped. Were it the last one, the block, Qt's, is left (a
           few bytes) rather than freed from this DLL's heap: the destroyed object kept no other.) */
        InterlockedDecrement(&kept_action_ref->weakref);
        kept_action_ref = NULL;
    }
    kept_action = NULL;
    size_t wn = strlen(want);
    if (!wn || wn >= sizeof kept_action_name || !qt_find || !qt_find_children || !qt_object_meta || !qt_from_utf8)
        return NULL;
    if (!windows_fresh) find_windows();
    void *name = NULL;
    qt_from_utf8(&name, want, (int)wn);   /* findChildren compares the name itself: no QString per object here */
    void *found = NULL;
    for (int w = 0; w < nwindows && !found; w++) {
        void *root = qt_find((uintptr_t)windows[w]);
        if (!root) continue;
        ListData *objs = (ListData *)qt_list_null;
        qt_find_children(root, &name, qt_object_meta, &objs, 1 /* Qt::FindChildrenRecursively */);
        for (int k = objs->begin; k < objs->end && !found; k++) {
            void *o = objs->array[k];
            void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)o)[1]);
            if (cast(o, "QAction")) found = o;
        }
        list_release(objs);
    }
    qt_string_dtor(&name);
    if (found && qt_weak_ref) {
        kept_action_ref = qt_weak_ref(found);
        if (kept_action_ref) {
            kept_action = found;
            memcpy(kept_action_name, want, wn + 1);
        }
    }
    return found;
}

/* Whether OBJ (a QObject) is the dock panel PANEL or a widget inside its widget. */
static int panel_holds(void *panel, void *obj)
{
    if (!panel || !obj) return 0;
    if (panel == obj) return 1;
    void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)obj)[1]);   /* qt_metacast */
    void *pw = qtn_widget_of ? qtn_widget(panel) : NULL;
    if (!pw || !qt_parent || !cast(obj, "QWidget")) return 0;
    for (void *w = obj; w; w = qt_parent(w))
        if (w == pw) return 1;
    return 0;
}

/* "tool" on a plain QDockWidget DOCK (OP show|park|float: floated at X, Y, W x H; hide: moved off the screen, still
   floating and painted; anything else: nothing). Answers as "tool" does: {"ok":b,"rect":[x,y,w,h]}. */
static void tool_dock_widget(void *dock, const char *op, int x, int y, int w, int h)
{
    static void (*set_floating)(void *, int);
    if (!set_floating)
        set_floating = (void (*)(void *, int))(void *)GetProcAddress(GetModuleHandleW(L"Qt5Widgets.dll"),
                                                                      "?setFloating@QDockWidget@@QEAAX_N@Z");
    int ok = 0;
    if ((!strcmp(op, "show") || !strcmp(op, "park")) && w > 100 && h > 100 && set_floating && qt_set_geometry) {
        set_floating(dock, 1);
        int rect[4] = {x, y, x + w - 1, y + h - 1};
        qt_set_geometry(dock, rect);
        HWND hwnd = qt_win_id ? (HWND)qt_win_id(dock) : NULL;
        if (hwnd) SetWindowPos(hwnd, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
        ok = 1;
    } else if (!strcmp(op, "hide")) {
        HWND hwnd = qt_win_id ? (HWND)qt_win_id(dock) : NULL;
        RECT at;
        if (hwnd && hwnd != main_window && GetWindowRect(hwnd, &at)) {
            SetWindowPos(hwnd, NULL, AWAY_X + 1400, at.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
            RedrawWindow(main_window, NULL, NULL, RDW_INVALIDATE | RDW_ERASE | RDW_ALLCHILDREN | RDW_UPDATENOW);
        }
        ok = 1;
    }
    void *wi = qt_query ? qt_query(dock) : NULL;
    int r[4] = {0, 0, -1, -1};
    if (wi) VCALL(wi, V_RECT, RectFn)(wi, r);
    emit("{\"ok\":%s,\"dock\":true,\"rect\":[%d,%d,%d,%d]}\n", ok ? "true" : "false", r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1);
}

/* The caption of PANEL, compared with UTF-8 NAME. */
static int panel_named(void *panel, const char *name)
{
    const void *caption = qtn_caption ? qtn_caption(panel) : NULL;
    return caption && same_text(qt_utf16(caption), name);
}

static int panel_docked(void *panel);

/* A document by name. Every new script is called "Script", so a name can match several: SPEC "NAME#K" is the K-th
   of them (0 first, Studio's order of opening, as the touch plugin's tabs report lists them); a bare NAME is the
   first, or with PREFER_DOCKED the first still in Studio's window (a script just opened, not yet floated: the first
   "Script" was already in its own window, and the new one was never floated). */
static void *panel_by_name(const char *spec, int prefer_docked)
{
    char name[256];
    int k = -1;
    snprintf(name, sizeof name, "%s", spec);
    char *hash = strrchr(name, '#');
    if (hash && hash[1]) {
        char *end = NULL;
        long v = strtol(hash + 1, &end, 10);
        if (end && !*end && v >= 0) { k = (int) v; *hash = 0; }
    }
    void *panels[64], *first = NULL;
    int n = document_panels(panels, 64), seen = 0;
    for (int i = 0; i < n; i++) {
        if (!panel_named(panels[i], name)) continue;
        if (k >= 0) {
            if (seen++ == k) return panels[i];
            continue;
        }
        if (!first) first = panels[i];
        if (!prefer_docked) break;
        if (panel_docked(panels[i])) return panels[i];
    }
    return first;
}

/* A panel's widget rectangle on screen (Qt's accessibility), and whether it is shown at all. */
static int panel_bounds(void *panel, int r[4])
{
    void *w = qtn_widget_of ? qtn_widget(panel) : NULL;
    void *wi = w ? qt_query(w) : NULL;
    r[0] = r[1] = r[2] = r[3] = 0;
    if (!wi) return 0;
    VCALL(wi, V_RECT, RectFn)(wi, r);
    r[2] = r[2] - r[0] + 1;
    r[3] = r[3] - r[1] + 1;
    return r[2] > 100 && r[3] > 0;
}

static int panel_rect(void *panel, int r[4])
{
    return panel_bounds(panel, r) && r[3] > 100;
}

/* A splitter can leave either child shorter than 100 px (91 px on rotation).
   Validate height on the complete window. The children must still be visible. */
static int stacked_bounds(void *upper, void *lower, int a[4], int b[4])
{
    return panel_bounds(upper, a) && panel_bounds(lower, b)
        && b[1] >= a[1] && b[1] + b[3] - a[1] > 100;
}

static void emit_stack(const int a[4], const int b[4])
{
    int left = a[0] < b[0] ? a[0] : b[0], up = a[1] < b[1] ? a[1] : b[1];
    int right = a[0] + a[2] > b[0] + b[2] ? a[0] + a[2] : b[0] + b[2];
    int down = a[1] + a[3] > b[1] + b[3] ? a[1] + a[3] : b[1] + b[3];
    emit("{\"ok\":true,\"combined\":true,\"rect\":[%d,%d,%d,%d],\"top\":[%d,%d,%d,%d],"
             "\"bottom\":[%d,%d,%d,%d]}\n", left, up, right - left, down - up,
             a[0], a[1], a[2], a[3], b[0], b[1], b[2], b[3]);
}

/* Whether WIDGET is ANCESTOR or inside it. */
static int inside(void *widget, void *ancestor)
{
    for (int k = 0; widget && k < 64; widget = qt_parent(widget), k++)
        if (widget == ancestor) return 1;
    return 0;
}

/* The panel of the script on screen: the one holding the keyboard focus, else the active one. */
/* A document still in Studio's own window (not floated into one of its own). */
static int panel_docked(void *panel)
{
    void *main_widget = main_window ? qt_find((uintptr_t)main_window) : NULL;
    void *w = qtn_widget_of ? qtn_widget(panel) : NULL;
    return w && qt_window_of && main_widget && qt_window_of(w) == main_widget;
}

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
static UINT_PTR rehide_timer;
static VOID CALLBACK rehide(HWND unused, UINT msg, UINT_PTR id, DWORD time)
{
    KillTimer(NULL, id);
    if (id == rehide_timer) rehide_timer = 0;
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
    /* Translate off-screen coordinates independently of hwnd's current position: on stay-open checkbox menus a rapid
       second click can arrive while the window is still temporarily on-screen from the previous click (or vice versa). */
    if (x <= OFF_SCREEN / 2) x -= OFF_SCREEN;
    RECT r;
    if (GetWindowRect(hwnd, &r) && r.left <= OFF_SCREEN / 2) {
        hide_suspended = 1;
        SetWindowPos(hwnd, HWND_TOPMOST, r.left - OFF_SCREEN, r.top, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE);
    }
    /* Input as from the mouse (Wine queues it like hardware input, with the cursor's position). */
    SetCursorPos(x, y);
    INPUT in[2] = {0};
    in[0].type = in[1].type = INPUT_MOUSE;
    in[0].mi.dwFlags = MOUSEEVENTF_LEFTDOWN;
    in[1].mi.dwFlags = MOUSEEVENTF_LEFTUP;
    SendInput(2, in, sizeof(INPUT));
    /* Posted messages come before input: hide again on a timer, after Studio has taken the click. */
    if (hide_suspended) {
        if (rehide_timer) KillTimer(NULL, rehide_timer);
        rehide_timer = SetTimer(NULL, 0, 250, rehide);
    }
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

/* The focus-loss throttle alone still draws one frame in four (RenderThrottleModel, hard-coded), which kept
   lavapipe's threads at ~100% CPU on a still place. Studio's Win32HardwareSleepListener (a Qt native event filter)
   takes a "skip render" blocker on a monitor-off power broadcast and drops it on monitor-on: no frames at all while
   resting. It checks only the message, wParam and the GUID_MONITOR_POWER_ON setting (Studio 0.747), not the window. */
static int monitor_sent, monitor_off;
static void monitor_power(int on)
{
    struct { GUID setting; DWORD length; DWORD data; } p = {
        {0x02731015, 0x4510, 0x4526, {0x99, 0xE6, 0xE5, 0xA1, 0x7E, 0xBD, 0x1A, 0xEA}}, 4, (DWORD)on };
    DWORD_PTR r = 0;
    monitor_sent = main_window && IsWindow(main_window)
        && SendMessageTimeoutW(main_window, WM_POWERBROADCAST, PBT_POWERSETTINGCHANGE, (LPARAM)&p,
                               SMTO_ABORTIFHUNG, 2000, &r);
    if (monitor_sent) monitor_off = !on;
}

static int is_glow_window(HWND hwnd)
{
    char cls[32];
    return hwnd && GetClassNameA(hwnd, cls, sizeof(cls)) > 0 && !strcmp(cls, "QtitanTitleBarGlowWindow");
}

static BOOL CALLBACK hide_menu_window(HWND hwnd, LPARAM unused)
{
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid == GetCurrentProcessId() && hwnd != main_window && IsWindowVisible(hwnd)) {
        if (is_glow_window(hwnd)) {
            RECT r;
            if (GetWindowRect(hwnd, &r) && r.left > OFF_SCREEN / 2)
                SetWindowPos(hwnd, NULL, OFF_SCREEN, r.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
            return TRUE;
        }
        hide_if_menu(hwnd);
    }
    return TRUE;
}

/* (A walk of its own: it runs from a timer on the UI thread, and the request thread may be filling windows[].
   hide_if_menu leaves anything but a popup menu alone, the main window too.) */
static void hide_all_menus(void)
{
    EnumWindows(hide_menu_window, 0);
}

static LRESULT CALLBACK on_window(int code, WPARAM wp, LPARAM lp);
static LRESULT CALLBACK on_window_pre(int code, WPARAM wp, LPARAM lp);
static HHOOK window_hook, window_pre_hook;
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

/* The Assistant's Settings dialog (its "..." menu) is a QWidgetPluginGui the Assistant plugin pins to 720 x 480. Its
 * page is Luau, laid out to the widget's size, so enlarging the Qt window afterwards did not reflow it. Redirecting
 * Studio's import of Qt's QWidget::setFixedSize(QSize) instead rewrites that 720 x 480 to the portrait size the app
 * asks for ("assistsize") at the moment the dialog is sized, so the page lays itself out to fit the phone's tab.
 * Only exact 720 x 480 setFixedSize calls are touched; other widgets (and other sizes) pass through. REA traced the
 * sizing to this path (StudioWidget::SetFixedSize, the Luau API, is a different, unused route here). */
static volatile LONG g_assist_w, g_assist_h;   /* the size a 720 x 480 setFixedSize is rewritten to (0: no rewrite) */
static unsigned char *g_assist_target;         /* the patched import slot, once hooked */
static volatile LONG g_assist_calls, g_assist_hits;   /* setFixedSize calls seen, and 720 x 480 ones rewritten */

/* The Assistant pins its Settings dialog to 720 x 480 through Qt's QWidget::setFixedSize (QSize overload: sz points at
   two int32s {width, height}). That one import is redirected so the 720 x 480 becomes the portrait size the app asks
   for; the Luau page, laid out to the widget's size, reflows to fit the phone's tab. setFixedSize is used almost only
   for fixed-size dialogs, so no other widget is disturbed (setMinimumSize/setMaximumSize, which many widgets call, are
   left alone). Every other size is passed through. */
typedef void (*QSizeSetter)(void *, const int *);
static QSizeSetter orig_fixed;
static HWND assist_dialog;   /* the window Studio keeps hidden and reuses on the next opening */

/* A turn changes the available room even when Studio never calls setFixedSize again. Ask Qt to
   update both size constraints on the existing dialog. Resolve the widget anew after each turn. */
static void refit_assistant(void)
{
    WCHAR title[64] = {0};
    if (!assist_dialog || !orig_fixed || !qt_find || g_assist_w <= 0 || g_assist_h <= 0) return;
    GetWindowTextW(assist_dialog, title, 64);
    if (wcscmp(title, L"Assistant Settings")) {
        assist_dialog = NULL;
        return;
    }
    void *widget = qt_find((uintptr_t)assist_dialog);
    if (!widget || !qt_find_children || !qt_widget_meta || !qt_null_string || !qt_list_null) return;
    /* The Luau surface has its own fixed size. Resizing just QDialog clipped a 1958-wide
       QEngineWidget inside a 1079-wide portrait client. Keep the two sizes together. */
    const void *any = qt_null_string;
    ListData *children = (ListData *)qt_list_null;
    qt_find_children(widget, &any, qt_widget_meta, &children, 0 /* Qt::FindDirectChildrenOnly */);
    for (int i = children->begin; i < children->end; ++i) {
        void *child = children->array[i];
        if (!qt_metacast_obj(child, "RBX::Studio::QEngineWidget")) continue;
        int size[2] = {g_assist_w, g_assist_h};
        orig_fixed(child, size);
        orig_fixed(widget, size);
        break;
    }
    list_release(children);
}

static void studio_set_fixed_qsize(void *widget, const int *sz)
{
    InterlockedIncrement(&g_assist_calls);
    if (g_assist_w > 0 && g_assist_h > 0 && sz && sz[0] == 720 && sz[1] == 480) {
        int rep[2] = {g_assist_w, g_assist_h};   /* a local QSize, so the caller's temporary is untouched */
        InterlockedIncrement(&g_assist_hits);
        orig_fixed(widget, rep);
        return;
    }
    orig_fixed(widget, sz);
}

/* Redirect Studio's import of Qt5Widgets' QWidget::setFixedSize(QSize) (like the QWidget::move hook). An import hook,
   so a Studio update that moves code leaves it working; an absent import simply leaves the setter alone. */
static void install_assist_hook(void)
{
    static int tried;
    if (tried || g_assist_target) return;
    tried = 1;
    HMODULE widgets = GetModuleHandleW(L"Qt5Widgets.dll");
    orig_fixed = widgets ? (QSizeSetter)(void *)GetProcAddress(widgets, "?setFixedSize@QWidget@@QEAAXAEBVQSize@@@Z") : NULL;
    if (!orig_fixed) return;
    unsigned char *base = (unsigned char *)GetModuleHandleW(NULL);
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    IMAGE_DATA_DIRECTORY *dir = &nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    for (IMAGE_IMPORT_DESCRIPTOR *d = (IMAGE_IMPORT_DESCRIPTOR *)(base + dir->VirtualAddress); dir->Size && d->Name; d++) {
        if (_stricmp((const char *)base + d->Name, "Qt5Widgets.dll")) continue;
        for (void **slot = (void **)(base + d->FirstThunk); *slot; slot++)
            if (*slot == (void *)orig_fixed) {
                void *mine = (void *)studio_set_fixed_qsize;
                write_code((unsigned char *)slot, (const unsigned char *)&mine, sizeof mine);
                g_assist_target = (unsigned char *)slot;
            }
    }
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
    /* Only snap into a right-strip panel when the popup originated near/inside the strip, not inside
       main_window's 3D viewport (otherwise Insert Object from the 3D viewport gets teleported off-crop). Opened
       from a panel's button, the pointer is over the strip: Explorer's "+" list opens left of its button, mostly
       over the main window's edge (851..1091 with Explorer at 963), and its left edge alone kept it there, half off
       the phone (2026-11-27, "the insert menu going offscreen"). */
    POINT cursor = {0, 0};
    int from_strip = GetCursorPos(&cursor) && cursor.x >= main.right - 8;
    if (p.left < main.right - 20 && !from_strip) return 0;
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

/* While switching Studio's theme via SettingsDialog, keep RobloxSettingsDialog parked off-screen
   (AUDIENCE_AWAY_X) before it ever paints a frame so fill.py never crops to it and the user never sees it flash. */
static DWORD silent_settings_until;

/* While File > Import / Export is opening Wine's Win32 file dialog (#32770), park it off-screen
   (AUDIENCE_AWAY_X) before it ever paints a frame so the user never sees the native Wine file explorer. */
static DWORD silent_filedialog_until;

static int is_silent_filedialog(HWND hwnd)
{
    if (!silent_filedialog_until || (int)(silent_filedialog_until - GetTickCount()) <= 0) return 0;
    if (!hwnd || hwnd == main_window) return 0;
    if (GetWindowLongW(hwnd, GWL_STYLE) & WS_CHILD) return 0;
    wchar_t cls[32] = {0};
    return GetClassNameW(hwnd, cls, 32) > 0 && !wcscmp(cls, L"#32770");
}

static int is_silent_settings(HWND hwnd)
{
    if (!silent_settings_until || (int)(silent_settings_until - GetTickCount()) <= 0) return 0;
    if (!hwnd || !qt_find || !qt_class_name) return 0;
    void *w = qt_find((uintptr_t)hwnd);
    if (!w) return 0;
    const void *meta = ((const void *(*)(const void *))((*(void ***)w)[0]))(w);
    return meta && !strcmp(qt_class_name(meta), "SettingsDialog::RobloxSettingsDialog");
}

static void studio_widget_move(void *widget, const int *at)
{
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    if (silent_settings_until && (int)(silent_settings_until - GetTickCount()) > 0 && meta && qt_class_name
            && !strcmp(qt_class_name(meta), "SettingsDialog::RobloxSettingsDialog")) {
        int away[2] = {5600, at ? at[1] : 0};
        qt_widget_move(widget, away);
        return;
    }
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

/* Studio's internet check. Publish, Publish As, Game Settings and other online features ask
   RBXMainWindow::CheckNetworkAndUserAuthentication first, which asks wininet's InternetGetConnectedState. Wine
   answers that from the routes it finds (a default gateway on an interface that is up), and Android lets no app
   see them (/proc/net/route and netlink route dumps are denied), so Studio said "Feature not available in offline
   mode" on a phone that was online and signed in (POCO F1, 2026-11-28). Studio's own requests still fail as ever
   when the phone really is offline; the app's offline mode keeps its own, separate path. */
static BOOL WINAPI studio_connected(DWORD *flags, DWORD reserved)
{
    (void)reserved;
    if (flags) *flags = 0x02;   /* INTERNET_CONNECTION_LAN */
    return TRUE;
}

static BOOL WINAPI studio_connected_ex(DWORD *flags, void *name, DWORD len, DWORD reserved)
{
    (void)name; (void)len;
    return studio_connected(flags, reserved);
}

/* Studio's imports of InternetGetConnectedState(Ex[AW]) made studio_connected, matched by name (the import's
   thunk may hold a forwarder's address rather than wininet's own). */
static void hook_connected_state(void)
{
    static int hooked;
    if (hooked) return;
    hooked = 1;
    unsigned char *base = (unsigned char *)GetModuleHandleW(NULL);
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    IMAGE_DATA_DIRECTORY *dir = &nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    for (IMAGE_IMPORT_DESCRIPTOR *d = (IMAGE_IMPORT_DESCRIPTOR *)(base + dir->VirtualAddress); dir->Size && d->Name; d++) {
        if (_stricmp((const char *)base + d->Name, "wininet.dll") || !d->OriginalFirstThunk) continue;
        IMAGE_THUNK_DATA *names = (IMAGE_THUNK_DATA *)(base + d->OriginalFirstThunk);
        void **slot = (void **)(base + d->FirstThunk);
        for (; names->u1.AddressOfData; names++, slot++) {
            if (IMAGE_SNAP_BY_ORDINAL(names->u1.Ordinal)) continue;
            const char *name = (const char *)((IMAGE_IMPORT_BY_NAME *)(base + names->u1.AddressOfData))->Name;
            void *mine = NULL;
            if (!strcmp(name, "InternetGetConnectedState")) mine = (void *)studio_connected;
            else if (!strcmp(name, "InternetGetConnectedStateExW") || !strcmp(name, "InternetGetConnectedStateExA"))
                mine = (void *)studio_connected_ex;
            if (mine) write_code((unsigned char *)slot, (const unsigned char *)&mine, sizeof mine);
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

/* The part of the script editor the app shows (X screen pixels: left, top, width, height; width 0 = none), from
   "popupfit". The editor's popups (autocomplete's list, its AutocompleteDocView beside it, tooltips) are placed by
   Studio for a desktop screen: the list ran past the editor's right edge and the description went to its left,
   outside what the app shows (2026-11-27, "have the class suggestion and autocomplete fit within the screen").
   They are kept inside it as they move (fit_popup, from on_window), the description under or over the
   list rather than beside it (the editor, phone-shaped, is too narrow for both). */
static volatile LONG fit_area[4];
static volatile LONG fit_seen, fit_stop, fit_moved;   /* (debugging, "popupfitinfo": calls, where they stopped, moves) */
#define FIT_LINE 20   /* about a script line's height: a list with no room under its line goes over it */
#define FIT_SLIVER 8
#define FIT_NEAR 700  /* how far from the editor a popup may be put to count as its own */
static int is_popup(HWND h);

static int qt_class_is(HWND h, const char *name)
{
    void *widget = qt_find ? qt_find((uintptr_t)h) : NULL;
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    return meta && qt_class_name && !strcmp(qt_class_name(meta), name);
}

static int frameless_popup(HWND h)
{
    LONG style = GetWindowLongW(h, GWL_STYLE);
    return h != main_window && (style & WS_POPUP) && (style & WS_CAPTION) != WS_CAPTION && GetAncestor(h, GA_ROOT) == h;
}

/* Which of the editor's popups H is, for who goes where: 0 autocomplete's list (it holds a list: stays by the line it
   is for), 1 the list's description (AutocompleteDocView: clear of the list), 2 any other (the signature help shown
   over the line while a call's arguments are typed, a tooltip: clear of both). */
static int has_list(void *iface, int depth)
{
    int n = iface ? VCALL(iface, V_CHILDCOUNT, CountFn)(iface) : 0;
    for (int i = 0; i < n && i < 8; i++) {
        void *child = VCALL(iface, V_CHILD, ChildFn)(iface, i);
        if (!child) continue;
        int role = VCALL(child, V_ROLE, RoleFn)(child);
        if (role == 0x21 /* List */ || role == 0x23 /* Tree */ || (depth < 2 && has_list(child, depth + 1))) return 1;
    }
    return 0;
}

static int popup_rank(HWND h)
{
    if (qt_class_is(h, "RBX::ScriptEditor::AutocompleteDocView")) return 1;
    return has_list(iface_of(h), 0) ? 0 : 2;
}

typedef struct { HWND self; int rank, n; RECT taken[6]; } FitPeers;

/* The editor's popups shown in the area that come before one (a lower rank): where it must not go. */
static BOOL CALLBACK fit_peer(HWND h, LPARAM lp)
{
    FitPeers *f = (FitPeers *)lp;
    RECT r;
    if (h == f->self || f->n >= 6 || !IsWindowVisible(h) || !frameless_popup(h) || !GetWindowRect(h, &r)
            || r.right - r.left <= FIT_SLIVER || r.bottom - r.top <= FIT_SLIVER || r.left < fit_area[0]
            || r.right > fit_area[0] + fit_area[2] || r.top < fit_area[1] || r.top > fit_area[1] + fit_area[3]
            || qt_class_is(h, "Qtitan::DockWindow") || popup_rank(h) >= f->rank)
        return TRUE;
    f->taken[f->n++] = r;
    return TRUE;
}

static int fit_clear(const FitPeers *f, int x, int y, int w, int h)
{
    for (int i = 0; i < f->n; i++)
        if (x < f->taken[i].right && x + w > f->taken[i].left && y < f->taken[i].bottom && y + h > f->taken[i].top)
            return 0;
    return 1;
}

/* Where popup H (at X,Y, W by HH) goes to be in the area; whether it moves. */
static int fit_place(HWND h, int x, int y, int w, int hh, int *ox, int *oy, int *ow)
{
    int fx = fit_area[0], fy = fit_area[1], fw = fit_area[2], fh = fit_area[3];
    fit_seen++;
    fit_stop = 1;
    if (fw <= 0 || fh <= 0 || w <= FIT_SLIVER || hh <= FIT_SLIVER || x <= OFF_SCREEN / 2 || x + w < fx - FIT_NEAR
            || x > fx + fw + FIT_NEAR || y + hh < fy - FIT_NEAR / 4 || y > fy + fh + FIT_NEAR)
        return 0;
    fit_stop = 2;
    if (!is_popup(h)) return 0;   /* (a menu, a floating panel) */
    fit_stop = 3;
    int rank = popup_rank(h), nx = x, ny = y, nw = w < fw ? w : fw;
    if (y + hh > fy + fh && y - FIT_LINE - hh >= fy && rank == 0)
        ny = y - FIT_LINE - hh;   /* the list with no room under its line: over it */
    else if (y < fy && rank == 2)
        ny = y + hh + FIT_LINE;   /* put over its line (signature help) with no room there: under it */
    if (nx + nw > fx + fw) nx = fx + fw - nw;
    if (nx < fx) nx = fx;
    if (ny + hh > fy + fh) ny = fy + fh - hh;
    if (ny < fy) ny = fy;
    if (rank > 0) {   /* clear of the popups before it: under one, else over one, else as it falls */
        FitPeers f = {h, rank, 0, {{0}}};
        EnumThreadWindows(GetCurrentThreadId(), fit_peer, (LPARAM)&f);
        if (!fit_clear(&f, nx, ny, nw, hh)) {
            int found = 0;
            for (int pass = 0; pass < 2 && !found; pass++)
                for (int i = 0; i < f.n && !found; i++) {
                    int ty = pass == 0 ? f.taken[i].bottom : f.taken[i].top - hh;
                    if (ty >= fy && ty + hh <= fy + fh && fit_clear(&f, nx, ty, nw, hh)) { ny = ty; found = 1; }
                }
        }
    }
    *ox = nx;
    *oy = ny;
    *ow = nw;
    return nx != x || ny != y || nw != w;
}

/* Popup H moved, resized or shown (WM_WINDOWPOSCHANGED): put in the area if it is not. Moved after the fact: Wine
   hands WH_CALLWNDPROC a copy of WM_WINDOWPOSCHANGING's WINDOWPOS, so changing it there did nothing. (Shown first
   where Studio put it, outside what the app shows: nothing of that is seen.) */
static void fit_popup(HWND h)
{
    RECT r;
    int x, y, w;
    if (fit_area[2] <= 0 || !IsWindowVisible(h) || !frameless_popup(h) || !GetWindowRect(h, &r)) return;
    if (!fit_place(h, r.left, r.top, r.right - r.left, r.bottom - r.top, &x, &y, &w)) return;
    fit_moved++;
    SetWindowPos(h, NULL, x, y, w, r.bottom - r.top,
                 SWP_NOZORDER | SWP_NOACTIVATE | (w == r.right - r.left ? SWP_NOSIZE : 0));
}

/* The popups after one (a higher rank) put again once it has moved or come up (Studio may place them first). */
static BOOL CALLBACK refit_after(HWND h, LPARAM rank)
{
    RECT r;
    if (IsWindowVisible(h) && frameless_popup(h) && GetWindowRect(h, &r) && r.left > OFF_SCREEN / 2
            && r.right > fit_area[0] - FIT_NEAR && r.left < fit_area[0] + fit_area[2] + FIT_NEAR
            && !qt_class_is(h, "Qtitan::DockWindow") && popup_rank(h) > (int)rank)
        fit_popup(h);
    return TRUE;
}

/* Pre-hook on WM_WINDOWPOSCHANGING: shifts QMenu windows off-screen BEFORE Wine maps/paints them on X11,
   eliminating visible native menu flashes and blocking Qt from moving a hidden menu back on-screen. */
/* Mobile mode: Studio's Manage Audience (its PublishPlaceAs plugin's WebView2 page, which can't run here) is shown by
   the app in Android's WebView instead (fill.py check_manage_audience closes this one). Kept away from its first show
   (moved there afterwards, its empty window was still seen over the place for a frame or two) at AWAY_X, which X still
   maps: at OFF_SCREEN Wine unmapped it and fill.py never found it. */
#define AUDIENCE_AWAY_X (AWAY_X + 1400)
static volatile HWND audience_window;   /* the last one kept away, for fill.py ("audience") */
static int manage_audience(HWND hwnd)
{
    WCHAR title[32];
    return GetWindowTextW(hwnd, title, 32) > 0 && !lstrcmpW(title, L"Manage Audience");
}

/* Desktop mode: Studio's own title bar (its logo, File, Edit..., the place's name) on the screen. studiowin.exe gives
   the window the screen's rectangle with that bar above its top edge; here, inside Studio, each such request is
   shifted down by the bar's height and made as much shorter. The window is the app's screen: it cannot be dragged or
   resized by its edges, and the minimize, maximize and close buttons (a child window of their own) are hidden. */
static int bar_on, bar_w, bar_h;   /* the screen's size, from studiowin's last request */

static void bar_frame(RECT *f)   /* the frame around the client area: left and top negative */
{
    SetRectEmpty(f);
    AdjustWindowRectEx(f, GetWindowLongW(main_window, GWL_STYLE), FALSE, GetWindowLongW(main_window, GWL_EXSTYLE));
}

static int is_caption_buttons(HWND hwnd)
{
    char cls[32];
    return hwnd && GetClassNameA(hwnd, cls, sizeof cls) > 0 && !strcmp(cls, "RBXCaptionButtonOverlay");
}

static void bar_place(WINDOWPOS *p)
{
    RECT f;
    bar_frame(&f);
    int moves = !(p->flags & SWP_NOMOVE), sizes = !(p->flags & SWP_NOSIZE);
    if (moves && sizes && p->x == f.left && p->y == f.top) {
        bar_w = p->cx - (f.right - f.left);
        bar_h = p->cy - (f.bottom - f.top);
    }
    if (bar_w <= 0 || bar_h <= 0) return;
    int w = bar_w + f.right - f.left, h = bar_h + 2 * f.bottom;
    if (moves) {
        p->x = f.left;
        p->y = -f.bottom;
    }
    /* (Larger is Studio's own doing: its docked panels need the room.) */
    if (sizes) {
        if (p->cx < w || moves) p->cx = w;
        if (p->cy < h || moves) p->cy = h;
    }
}

/* A press on the bar's empty part, its logo (the window menu) or an edge: not the menus, which are client area. */
static int bar_press(UINT msg, WPARAM part)
{
    if (msg != WM_NCLBUTTONDOWN && msg != WM_NCLBUTTONDBLCLK && msg != WM_NCRBUTTONDOWN && msg != WM_NCRBUTTONUP) return 0;
    return part == HTCAPTION || part == HTSYSMENU || part == HTMINBUTTON || part == HTMAXBUTTON || part == HTCLOSE
        || (part >= HTSIZEFIRST && part <= HTSIZELAST);
}

/* In front of Studio's own window procedure. (Not in the hooks: Wine gives them a copy of the WINDOWPOS.) */
static HWND bar_window;
static WNDPROC bar_next;
static LRESULT CALLBACK bar_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp)
{
    if (bar_on && hwnd == main_window) {
        if (msg == WM_WINDOWPOSCHANGING && lp && !IsIconic(hwnd)) bar_place((WINDOWPOS *)lp);
        if (bar_press(msg, wp)) return 0;
    }
    return CallWindowProcW(bar_next, hwnd, msg, wp, lp);
}

/* W and H: the screen, from fill.py. (Not from the window: with the bar above the screen Wine cut it short.) */
static int bar_show(int on, int w, int h)
{
    RECT f;
    HWND buttons = FindWindowExW(main_window, NULL, L"RBXCaptionButtonOverlay", NULL);
    bar_frame(&f);
    if (on) {
        int changed = !bar_on || w != bar_w || h != bar_h;
        if (bar_window != main_window) {
            bar_next = (WNDPROC)GetWindowLongPtrW(main_window, GWLP_WNDPROC);
            bar_window = main_window;
            SetWindowLongPtrW(main_window, GWLP_WNDPROC, (LONG_PTR)bar_proc);
        }
        bar_on = 1;
        bar_w = w;
        bar_h = h;
        if (buttons && IsWindowVisible(buttons)) ShowWindow(buttons, SW_HIDE);
        if (changed)   /* (as studiowin asks; bar_place shifts it) */
            SetWindowPos(main_window, NULL, f.left, f.top, w + f.right - f.left, h + f.bottom - f.top,
                         SWP_NOZORDER | SWP_NOACTIVATE);
    } else if (bar_on) {
        bar_on = 0;
        if (buttons) ShowWindow(buttons, SW_SHOWNA);
        if (bar_w > 0 && bar_h > 0)
            SetWindowPos(main_window, NULL, f.left, f.top, bar_w + f.right - f.left, bar_h + f.bottom - f.top,
                         SWP_NOZORDER | SWP_NOACTIVATE);
    }
    return bar_on;
}

static LRESULT CALLBACK on_window_pre(int code, WPARAM wp, LPARAM lp)
{
    CWPSTRUCT *m = (CWPSTRUCT *)lp;
    /* Park Qtitan's 4 px drop-shadow windows (WS_EX_LAYERED) off-screen unconditionally (even on
       SWP_NOMOVE / initial CreateWindowEx(WS_VISIBLE)) so no black halo ever paints on non-composited X11. */
    if (code == HC_ACTION && m->message == WM_WINDOWPOSCHANGING && is_glow_window(m->hwnd)) {
        WINDOWPOS *p = (WINDOWPOS *)m->lParam;
        if (p) {
            RECT r;
            int on_screen = !(p->flags & SWP_NOMOVE) ? (p->x > OFF_SCREEN / 2)
                    : (GetWindowRect(m->hwnd, &r) && r.left > OFF_SCREEN / 2);
            if (on_screen) {
                p->x = OFF_SCREEN;
                p->flags &= ~SWP_NOMOVE;
                p->flags |= SWP_NOACTIVATE;
            }
        }
        return CallNextHookEx(window_pre_hook, code, wp, lp);
    }
    if (code == HC_ACTION && m->message == WM_WINDOWPOSCHANGING) {
        WINDOWPOS *p = (WINDOWPOS *)m->lParam;
        int silent = is_silent_settings(m->hwnd) || is_silent_filedialog(m->hwnd);
        int audience = !silent && hide_menus && manage_audience(m->hwnd);
        /* (Every move that would bring it on screen, not only its show: Qt centres it on Studio right after.) */
        if (p && (!(p->flags & SWP_NOMOVE) || (p->flags & SWP_SHOWWINDOW)) && m->hwnd != main_window
                && (audience || silent)) {
            RECT r;
            if (audience) audience_window = m->hwnd;
            else p->flags |= SWP_NOACTIVATE;
            if (!(p->flags & SWP_NOMOVE)) {
                if (!IS_AWAY(p->x)) p->x = AUDIENCE_AWAY_X;
            } else if (GetWindowRect(m->hwnd, &r) && !IS_AWAY(r.left)) {
                p->x = AUDIENCE_AWAY_X;
                p->y = r.top;
                p->flags &= ~SWP_NOMOVE;
            }
        }
    }
    if (code == HC_ACTION && hide_menus && !hide_suspended && m->message == WM_WINDOWPOSCHANGING) {
        WINDOWPOS *p = (WINDOWPOS *)m->lParam;
        if (p && ((!(p->flags & SWP_NOMOVE) && p->x > OFF_SCREEN / 2) || (p->flags & SWP_SHOWWINDOW))) {
            LONG style = GetWindowLongW(m->hwnd, GWL_STYLE);
            if ((style & WS_POPUP) && (style & WS_CAPTION) != WS_CAPTION) {
                void *iface = iface_of(m->hwnd);
                if (iface && VCALL(iface, V_ROLE, RoleFn)(iface) == ROLE_POPUPMENU) {
                    if (!(p->flags & SWP_NOMOVE)) {
                        p->x += OFF_SCREEN;
                    } else {
                        RECT r;
                        if (GetWindowRect(m->hwnd, &r) && r.left > OFF_SCREEN / 2) {
                            p->x = OFF_SCREEN + r.left;
                            p->y = r.top;
                            p->flags &= ~SWP_NOMOVE;
                        }
                    }
                }
            }
        }
    }
    return CallNextHookEx(window_pre_hook, code, wp, lp);
}

static LRESULT CALLBACK on_window(int code, WPARAM wp, LPARAM lp)
{
    CWPRETSTRUCT *m = (CWPRETSTRUCT *)lp;
    if (code == HC_ACTION && bar_on && (m->message == WM_SHOWWINDOW || m->message == WM_WINDOWPOSCHANGED)
            && is_caption_buttons(m->hwnd) && IsWindowVisible(m->hwnd))
        ShowWindow(m->hwnd, SW_HIDE);
    if (code == HC_ACTION && m->hwnd != main_window
            && (m->message == WM_SHOWWINDOW || m->message == WM_WINDOWPOSCHANGED)
            && is_glow_window(m->hwnd)) {
        RECT r;
        if (GetWindowRect(m->hwnd, &r) && r.left > OFF_SCREEN / 2)
            SetWindowPos(m->hwnd, NULL, OFF_SCREEN, r.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
        return CallNextHookEx(window_hook, code, wp, lp);
    }
    /* (Qt gives the window its title after showing it: caught as the title is set, or as it is shown.) */
    if (code == HC_ACTION && m->hwnd != main_window
            && (m->message == WM_SETTEXT || m->message == WM_WINDOWPOSCHANGED || m->message == WM_SHOWWINDOW)) {
        int silent = is_silent_settings(m->hwnd) || is_silent_filedialog(m->hwnd);
        int audience = !silent && hide_menus && manage_audience(m->hwnd);
        if (audience || silent) {
            RECT r;
            if (audience) audience_window = m->hwnd;
            if (GetWindowRect(m->hwnd, &r) && !IS_AWAY(r.left))
                SetWindowPos(m->hwnd, NULL, AUDIENCE_AWAY_X, r.top, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
        }
    }
    if (code == HC_ACTION && m->message == WM_WINDOWPOSCHANGED && fit_area[2] > 0 && frameless_popup(m->hwnd)
            && !(((WINDOWPOS *)m->lParam)->flags & SWP_HIDEWINDOW)) {
        RECT r;
        if (GetWindowRect(m->hwnd, &r) && r.left > OFF_SCREEN / 2 && r.right > fit_area[0] - FIT_NEAR
                && r.left < fit_area[0] + fit_area[2] + FIT_NEAR && is_popup(m->hwnd)) {
            int rank = popup_rank(m->hwnd);
            fit_popup(m->hwnd);
            if (rank < 2) EnumThreadWindows(GetCurrentThreadId(), refit_after, (LPARAM)rank);
        }
    }
    if (code == HC_ACTION && hide_menus && ((m->message == WM_SHOWWINDOW && m->wParam)
            || (m->message == WM_WINDOWPOSCHANGED && (((WINDOWPOS *)m->lParam)->flags & SWP_SHOWWINDOW)))) {
        hide_if_menu(m->hwnd);
        hide_if_panel_window(m->hwnd);
    } else if (code == HC_ACTION && m->message == WM_WINDOWPOSCHANGED) {
        WINDOWPOS *p = (WINDOWPOS *)m->lParam;
        if (hide_menus && !hide_suspended && p && !(p->flags & SWP_NOMOVE) && p->x > OFF_SCREEN / 2)
            hide_if_menu(m->hwnd);
        moved(m->hwnd);
    }
    return CallNextHookEx(window_hook, code, wp, lp);
}

/* Whether window H of Studio's may be a menu or one of the popups "popups" reports, from its Win32 style and size
   alone (callable off the UI thread): a WS_POPUP window other than the main one, without a title bar, and more
   than a sliver. In the mobile layout the floated panels (Explorer, Properties...) are WS_POPUP too, but captioned,
   and Qtitan draws each one's shadow with four WS_POPUP windows 4 px thin: with those counted a popup was always up.
   Menus, Explorer's Insert Object list, combo box lists and tooltips have no caption. */
#define SLIVER 8
static int popup_candidate(HWND h)
{
    LONG style = GetWindowLongW(h, GWL_STYLE);
    RECT r;
    return h != main_window && (style & WS_POPUP) && (style & WS_CAPTION) != WS_CAPTION && GetWindowRect(h, &r)
        && r.right - r.left > SLIVER && r.bottom - r.top > SLIVER;
}

/* A popup of Studio's other than a menu: a frameless window, not the main one or a floating panel's. */
static int is_popup(HWND h)
{
    if (!popup_candidate(h)) return 0;
    void *widget = qt_find((uintptr_t)h);
    const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
    if (!meta || !strcmp(qt_class_name(meta), "Qtitan::DockWindow")) return 0;
    void *iface = iface_of(h);
    return !iface || VCALL(iface, V_ROLE, RoleFn)(iface) != ROLE_POPUPMENU;
}

/* A widget given its font at PX pixels (item views draw their rows in it: a style sheet's font-size does not reach
   them). */
static void set_font_pixels(void *widget, int px)
{
    if (!qt_font_of || !qt_font_copy || !qt_font_set_pixels || !qt_set_font || !qt_font_dtor) return;
    void *font[4] = {0};   /* QFont: a pointer and the resolve mask */
    qt_font_copy(font, qt_font_of(widget));
    qt_font_set_pixels(font, px);
    qt_set_font(widget, font);
    qt_font_dtor(font);
}

/* Studio Settings' parts under DIALOG (SettingsDialog): its settings tree, the categories' table, the search field and
   the splitter between them. tree is NULL in any other window. */
typedef struct { void *tree, *table, *filter, *splitter; } SettingsParts;

static SettingsParts settings_parts(void *dialog)
{
    SettingsParts p = {0};
    if (!dialog || !qt_find_children || !qt_object_meta || !qt_class_name || !qt_from_utf8) return p;
    void *name = NULL;
    qt_from_utf8(&name, "", 0);
    struct { int ref, alloc, begin, end; void *array[1]; } *list = (void *)qt_list_null;
    qt_find_children(dialog, &name, qt_object_meta, &list, 1);
    qt_string_dtor(&name);
    for (int k = list->begin; k < list->end; k++) {
        void *o = list->array[k];
        const void *meta = ((const void *(*)(const void *))((*(void ***)o)[0]))(o);
        const char *c = meta ? qt_class_name(meta) : "";
        if (!strcmp(c, "SettingsDialog::SettingsTreeWidget")) p.tree = o;
        else if (!strcmp(c, "QTableWidget")) p.table = o;
        else if (!strcmp(c, "SettingsDialog::RobloxSettingsFilter")) p.filter = o;
        else if (!strcmp(c, "QSplitter")) p.splitter = o;
    }
    list_release(list);
    return p;
}

#define SHEET_MARK "\n/*sd*/"   /* where the app's rules begin in a style sheet */

/* DIALOG's own style sheet with its text and buttons sized for PX pixels. */
/* SHEET (a style sheet, edited in place, at most CAP bytes) with every font size in it made PX pixels: "font-size: 11px"
   and the size in a "font:" shorthand ("font: bold 11pt ..."). A rule of the sheet's own with a type or name selector
   (QPushButton#save { font: 11px }) is more specific than the "* { font-size }" added after it, which then never
   reached that widget: Beta Features' Save and Cancel kept tiny text. */
static void sheet_font_sizes(char *sheet, size_t cap, int px)
{
    char out[8192];
    size_t o = 0;
    const char *at = sheet;
    while (*at && o + 32 < sizeof out) {
        int is_font = !strncmp(at, "font-size", 9) || (!strncmp(at, "font", 4) && (at[4] == ':' || at[4] == ' '));
        if (!is_font) { out[o++] = *at++; continue; }
        const char *colon = strchr(at, ':'), *end = colon ? strpbrk(colon, ";}") : NULL;
        if (!colon || !end) { out[o++] = *at++; continue; }
        /* The declaration's name and colon as they are, then its value with each NUMBER(px|pt) replaced. */
        while (at <= colon && o + 32 < sizeof out) out[o++] = *at++;
        while (at < end && o + 32 < sizeof out) {
            if ((*at >= '0' && *at <= '9') || (*at == '.' && at[1] >= '0' && at[1] <= '9')) {
                const char *num = at;
                while (at < end && ((*at >= '0' && *at <= '9') || *at == '.')) at++;
                if (at + 1 < end + 1 && (!strncmp(at, "px", 2) || !strncmp(at, "pt", 2))) {
                    o += snprintf(out + o, sizeof out - o, "%dpx", px);
                    at += 2;
                } else {
                    while (num < at) out[o++] = *num++;
                }
            } else {
                out[o++] = *at++;
            }
        }
    }
    out[o] = 0;
    if (o < cap) memcpy(sheet, out, o + 1);
}

static void dialog_sheet(void *widget, int px)
{
    char css[8192], old[6144] = "";
    if (qt_style_sheet) {
        void *str = NULL;
        qt_style_sheet(widget, &str);
        const unsigned short *u = qt_utf16(&str);
        if (u && *u) WideCharToMultiByte(CP_UTF8, 0, (const WCHAR *)u, -1, old, sizeof old, NULL, NULL);
        qt_string_dtor(&str);
    }
    char *mine = strstr(old, SHEET_MARK);
    if (mine) *mine = 0;
    sheet_font_sizes(old, sizeof old, px);
    snprintf(css, sizeof css, "%s" SHEET_MARK "\n* { font-size: %dpx; }\n"
             "QPushButton { min-height: %dpx; padding: %dpx %dpx; }\n"
             "QCheckBox::indicator, QRadioButton::indicator { width: %dpx; height: %dpx; }\n",
             old, px, px * 2, px / 4, px, px, px);
    void *str = NULL;
    qt_from_utf8(&str, css, -1);
    qt_set_style_sheet(widget, &str);
    qt_string_dtor(&str);
}

/* Every widget under DIALOG with its text at PX pixels, for a window the app shows as a tab: the dialog's own style
   sheet does not reach a widget with a font or a font-size of its own (Beta Features had three sizes of text). */
static void fonts_everywhere(void *dialog, int px)
{
    if (!dialog || !qt_find_children || !qt_widget_meta || !qt_from_utf8) return;
    void *name = NULL;
    qt_from_utf8(&name, "", 0);
    struct { int ref, alloc, begin, end; void *array[1]; } *list = (void *)qt_list_null;
    qt_find_children(dialog, &name, qt_widget_meta, &list, 1);
    qt_string_dtor(&name);
    for (int k = list->begin; k < list->end; k++) {
        void *o = list->array[k];
        set_font_pixels(o, px);
        if (!qt_style_sheet || !qt_set_style_sheet || !qt_utf16) continue;
        char old[3072] = "", css[4096];
        void *str = NULL;
        qt_style_sheet(o, &str);
        const unsigned short *u = qt_utf16(&str);
        int len = u && *u ? WideCharToMultiByte(CP_UTF8, 0, (const WCHAR *)u, -1, old, sizeof old, NULL, NULL) : 0;
        qt_string_dtor(&str);
        if (len <= 1) continue;
        char *mine = strstr(old, SHEET_MARK);   /* the size from an earlier fit is replaced, not piled up */
        if (mine) *mine = 0;
        sheet_font_sizes(old, sizeof old, px);
        snprintf(css, sizeof css, strchr(old, '{') ? "%s" SHEET_MARK "\n* { font-size: %dpx; }\n"
                                                   : "* { %s }" SHEET_MARK "\n* { font-size: %dpx; }\n", old, px);
        /* Studio's on/off switch ("Auto-Enable Upcoming Features") is a 40 x 24 button with a picture stretched over
           it. dialog_sheet's QPushButton rule made it twice as tall and no wider: a narrow oval. Its own sheet outranks
           that one: the switch keeps its shape, larger by as much as the text is (Studio's is 12 px). */
        if (strstr(old, "/Toggle/toggle_")) {
            size_t at = strlen(css);
            snprintf(css + at, sizeof css - at,
                     "QPushButton { min-width: %dpx; max-width: %dpx; min-height: %dpx; max-height: %dpx; padding: 0; }\n",
                     px * 40 / 12, px * 40 / 12, px * 2, px * 2);
        }
        /* Beta Features' row ticks are Studio's: 14 px in from the left of a 33 px cell, room for its own small box,
           not the phone's (its right half was cut off). Centred in the cell instead, and no wider than it. */
        if (strstr(old, "* {margin-left: 14px;}")) {
            size_t at = strlen(css);
            int box = px < 31 ? px : 31;
            snprintf(css + at, sizeof css - at,
                     "QCheckBox { margin-left: %dpx; }\nQCheckBox::indicator { width: %dpx; height: %dpx; }\n",
                     (33 - box) / 2, box, box);
        }
        void *sheet = NULL;
        qt_from_utf8(&sheet, css, -1);
        qt_set_style_sheet(o, &sheet);
        qt_string_dtor(&sheet);
    }
    list_release(list);
}

/* Boundaries between QColorDialog's native controls, relative to the client.
   Android displays the same pixels in rows or columns and maps taps back. */
static void emit_color_layout(void *dialog)
{
    if (!qt_frame_geometry || !qt_find_children || !qt_widget_meta || !qt_from_utf8 || !qt_class_name) return;
    void *name = NULL;
    qt_from_utf8(&name, "", 0);
    struct { int ref, alloc, begin, end; void *array[1]; } *list = (void *)qt_list_null;
    qt_find_children(dialog, &name, qt_widget_meta, &list, 1);
    qt_string_dtor(&name);
    for (int k = list->begin; k < list->end; k++) {
        void *widget = list->array[k];
        const void *meta = ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget);
        if (!meta || strcmp(qt_class_name(meta), "QColorPicker")) continue;
        int rect[4];
        qt_frame_geometry(widget, rect);
        int left = rect[0], bottom = rect[3] + 1;
        for (void *p = qt_parent(widget); p && p != dialog; p = qt_parent(p)) {
            qt_frame_geometry(p, rect);
            left += rect[0];
            bottom += rect[1];
        }
        emit(",\"picker\":[%d,%d]", left, bottom);
        break;
    }
    list_release(list);
}

/* Studio Settings, W pixels wide, laid out for a phone with its text at PX pixels (tuned on the emulator, 2026-11-14;
   the app shows it as a tab of its own, as wide as the screen). On a desktop it is the categories in a column left of
   the settings: on the phone's width that left the settings' values off the right edge, behind a scroll bar. So the
   categories go above the settings (the splitter turned), as tall as their seven rows and no taller; the settings take
   the whole width, names in the left half, values in the right; the rows and the search field grow with the text.
   On a landscape screen (W wider than H) the categories stay in their column: above the settings they took the little
   height there is. Any other dialog: nothing. */
static void settings_layout(void *dialog, int px, int w, int h)
{
    SettingsParts p = settings_parts(dialog);
    void *tree = p.tree, *table = p.table, *filter = p.filter, *splitter = p.splitter;
    if (!tree) return;
    int row = px * 17 / 10;
    int wide = w > h;
    if (splitter && qt_splitter_orient) qt_splitter_orient(splitter, wide ? 1 /* Qt::Horizontal */ : 2 /* Qt::Vertical */);
    if (table) {
        set_font_pixels(table, px);
        void *vh = qt_table_vheader ? qt_table_vheader(table) : NULL;
        if (vh && qt_default_section) qt_default_section(vh, row);
        int rows = qt_table_rows ? qt_table_rows(table) : 7;
        if (rows < 1 || rows > 20) rows = 7;
        if (qt_set_min_height && qt_set_max_height) {
            qt_set_min_height(table, row * 3);
            qt_set_max_height(table, wide ? 16777215 /* QWIDGETSIZE_MAX */ : row * rows + 8);
        }
    }
    if (filter) {
        set_font_pixels(filter, px);
        if (qt_set_min_height && qt_set_max_height) qt_set_min_height(filter, px * 2), qt_set_max_height(filter, px * 2);
    }
    set_font_pixels(tree, px);
    /* The names' column is sized to its contents by Studio: made interactive first, or the width is not taken. */
    void *header = qt_tree_header ? qt_tree_header(tree) : NULL;
    if (header && qt_section_mode) qt_section_mode(header, 0, 0 /* QHeaderView::Interactive */);
    if (qt_set_column_width) qt_set_column_width(tree, 0, wide ? w * 3 / 8 : w / 2);
}

/* Runs on Studio's UI thread. */
/* ---- Frame cap ("framecap N"): Void Studio's low-battery cap (the app's Settings).
   Studio draws through DXVK's DXGI swap chain. Its Present and Present1 are hooked in the vtables of DXVK's
   swap chain classes (DxgiSwapChain and the DxgiSwapChainDispatcher wrapped around it), found through their
   Itanium RTTI in dxgi.dll: the class name string, the typeinfo pointing at it, the vtable pointing at that
   (no second D3D device made to read a vtable from: on a phone that is a second Vulkan device's memory).
   With a cap on, a present comes at least 1/N s after the last one: Studio's render thread waits there, so
   it renders no more often, and DXVK and the GPU driver have that much less to do. A present inside another
   (the dispatcher calling the swap chain) is passed straight on. "framecap 0" turns it off; the hooks stay. */
typedef long (__stdcall *PresentFn)(void *, unsigned, unsigned);
typedef long (__stdcall *Present1Fn)(void *, unsigned, unsigned, const void *);
static PresentFn cap_present[2];
static Present1Fn cap_present1[2];
static volatile LONG cap_interval_us;   /* 0: no cap */
static volatile LONG cap_presents;      /* presents since the last "framecap" ask (Studio's frame count) */
static LONGLONG cap_freq;
static DWORD cap_depth_tls = TLS_OUT_OF_INDEXES;
static int cap_hooked;
/* Each swap chain's last present, apart: one time for all of them made a second swap chain's presents (a panel's,
   the ribbon's) count against the 3D view's, and a 30 fps cap gave it 15. A few slots, the oldest one reused. */
#define CAP_SLOTS 8
static struct { void *chain; LONGLONG last; } cap_slots[CAP_SLOTS];
static SRWLOCK cap_lock = SRWLOCK_INIT;

static int cap_slot(void *chain)   /* cap_lock held */
{
    int free = -1, oldest = 0;
    for (int i = 0; i < CAP_SLOTS; i++) {
        if (cap_slots[i].chain == chain) return i;
        if (!cap_slots[i].chain && free < 0) free = i;
        if (cap_slots[i].last < cap_slots[oldest].last) oldest = i;
    }
    int i = free >= 0 ? free : oldest;
    cap_slots[i].chain = chain;
    cap_slots[i].last = 0;
    return i;
}

static void cap_pace(void *chain)
{
    LONG interval = cap_interval_us;
    LARGE_INTEGER now;
    QueryPerformanceCounter(&now);
    AcquireSRWLockExclusive(&cap_lock);
    LONGLONG last = cap_slots[cap_slot(chain)].last;
    ReleaseSRWLockExclusive(&cap_lock);
    if (interval > 0 && cap_freq) {
        LONGLONG step = cap_freq * interval / 1000000, due = last + step;
        if (now.QuadPart < due) {
            DWORD ms = (DWORD)((due - now.QuadPart) * 1000 / cap_freq);
            if (ms > 0) Sleep(ms > 1000 ? 1000 : ms);
            QueryPerformanceCounter(&now);
        }
        /* The next one is due a step after this one was, unless this came late: then a step after now. */
        last = now.QuadPart > due + step ? now.QuadPart : (due > now.QuadPart ? now.QuadPart : due);
    } else {
        last = now.QuadPart;
    }
    AcquireSRWLockExclusive(&cap_lock);
    cap_slots[cap_slot(chain)].last = last;
    ReleaseSRWLockExclusive(&cap_lock);
}

static int cap_enter(void)
{
    uintptr_t depth = (uintptr_t)TlsGetValue(cap_depth_tls);
    TlsSetValue(cap_depth_tls, (void *)(depth + 1));
    return depth == 0;
}

static void cap_leave(void)
{
    TlsSetValue(cap_depth_tls, (void *)((uintptr_t)TlsGetValue(cap_depth_tls) - 1));
}

#define CAP_HOOKS(i) \
static long __stdcall cap_present_##i(void *self, unsigned sync, unsigned flags) \
{ \
    if (cap_enter() && !(flags & 1 /* DXGI_PRESENT_TEST */)) { InterlockedIncrement(&cap_presents); cap_pace(self); } \
    long hr = cap_present[i](self, sync, flags); \
    cap_leave(); \
    return hr; \
} \
static long __stdcall cap_present1_##i(void *self, unsigned sync, unsigned flags, const void *params) \
{ \
    if (cap_enter() && !(flags & 1)) { InterlockedIncrement(&cap_presents); cap_pace(self); } \
    long hr = cap_present1[i](self, sync, flags, params); \
    cap_leave(); \
    return hr; \
}
CAP_HOOKS(0)
CAP_HOOKS(1)

/* The vtable (its first function slot) of the dxgi.dll class whose Itanium typeinfo name is NAME, or NULL. */
static void **cap_find_vtable(HMODULE dll, const char *name)
{
    IMAGE_DOS_HEADER *dos = (IMAGE_DOS_HEADER *)dll;
    IMAGE_NT_HEADERS64 *nt = (IMAGE_NT_HEADERS64 *)((char *)dll + dos->e_lfanew);
    unsigned char *base = (unsigned char *)dll;
    size_t size = nt->OptionalHeader.SizeOfImage, len = strlen(name) + 1;
    IMAGE_SECTION_HEADER *sec = IMAGE_FIRST_SECTION(nt);
    uintptr_t str = 0;
    for (int i = 0; i < nt->FileHeader.NumberOfSections && !str; i++) {
        if (sec[i].Characteristics & IMAGE_SCN_MEM_EXECUTE) continue;
        unsigned char *p = base + sec[i].VirtualAddress, *end = p + sec[i].Misc.VirtualSize;
        for (; p + len <= end; p++)
            if (*p == (unsigned char)name[0] && !memcmp(p, name, len) && (p == base || p[-1] == 0)) { str = (uintptr_t)p; break; }
    }
    if (!str) return NULL;
    /* typeinfo: {vptr, name, ...}; vtable: {offset to top = 0, &typeinfo, functions...}. */
    for (int i = 0; i < nt->FileHeader.NumberOfSections; i++) {
        if (sec[i].Characteristics & IMAGE_SCN_MEM_EXECUTE) continue;
        uintptr_t *p = (uintptr_t *)(base + sec[i].VirtualAddress), *end = (uintptr_t *)(base + sec[i].VirtualAddress + sec[i].Misc.VirtualSize);
        for (uintptr_t *q = p + 1; q < end; q++) {
            if (*q != str) continue;
            uintptr_t typeinfo = (uintptr_t)(q - 1);
            for (int j = 0; j < nt->FileHeader.NumberOfSections; j++) {
                if (sec[j].Characteristics & IMAGE_SCN_MEM_EXECUTE) continue;
                uintptr_t *r = (uintptr_t *)(base + sec[j].VirtualAddress), *rend = (uintptr_t *)(base + sec[j].VirtualAddress + sec[j].Misc.VirtualSize);
                for (uintptr_t *v = r + 1; v + 1 < rend; v++)
                    if (*v == typeinfo && v[-1] == 0 && v[1] >= (uintptr_t)base && v[1] < (uintptr_t)base + size)
                        return (void **)(v + 1);
            }
        }
    }
    return NULL;
}

static void *cap_patch(void **slot, void *hook)
{
    DWORD old;
    void *orig = *slot;
    if (orig == hook || !VirtualProtect(slot, sizeof *slot, PAGE_READWRITE, &old)) return orig;
    *slot = hook;
    VirtualProtect(slot, sizeof *slot, old, &old);
    return orig;
}

static int cap_install(void)
{
    if (cap_hooked) return cap_hooked;
    HMODULE dxgi = GetModuleHandleW(L"dxgi.dll");
    if (!dxgi) return 0;
    LARGE_INTEGER f;
    QueryPerformanceFrequency(&f);
    cap_freq = f.QuadPart;
    if (cap_depth_tls == TLS_OUT_OF_INDEXES) cap_depth_tls = TlsAlloc();
    const char *names[2] = {"N4dxvk23DxgiSwapChainDispatcherE", "N4dxvk13DxgiSwapChainE"};
    PresentFn hooks[2] = {cap_present_0, cap_present_1};
    Present1Fn hooks1[2] = {cap_present1_0, cap_present1_1};
    int found = 0;
    for (int i = 0; i < 2; i++) {
        void **vt = cap_find_vtable(dxgi, names[i]);
        if (!vt) continue;
        /* IUnknown 3, IDXGIObject 4, IDXGIDeviceSubObject 1: Present is slot 8; Present1 slot 22 (IDXGISwapChain1). */
        cap_present[i] = (PresentFn)cap_patch(&vt[8], (void *)hooks[i]);
        cap_present1[i] = (Present1Fn)cap_patch(&vt[22], (void *)hooks1[i]);
        found |= 1 << i;
    }
    cap_hooked = found;
    return found;
}

/* ---- Lavapipe queue/query serialization ("lvpsync"): fixes Mesa lavapipe + DXVK main-thread hangs.
   Mesa lavapipe (libvulkan_lvp.so) uses a single non-thread-safe Gallium llvmpipe_context (device->queue.ctx).
   lvp_ResetQueryPool, lvp_DestroyQueryPool, and lvp_shader_destroy (vkDestroyPipeline) call into device->queue.ctx
   without locking against vkQueueSubmit, and lvp_GetQueryPoolResults releases the queue after DeviceWaitIdle before
   calling get_query_result. Under DXVK, dxvk-cs calls vkResetQueryPool concurrently with dxvk-submit's vkQueueSubmit;
   two threads enter lp_setup_flush simultaneously on the same llvmpipe setup context, double-queuing one scene
   (fence count=8/4) and orphaning another (issued=0, count=0/4). When dxvk-cs later resets a query referencing the
   orphaned fence, llvmpipe_destroy_query blocks forever in lp_fence_wait -> Studio's D3D Frame query times out and
   Main deadlocks (RBXCRASH-HangDetected).
   Serializing those winevulkan.dll unix calls with a recursive CRITICAL_SECTION around __wine_unix_call_dispatcher
   eliminates the race across both x86_64 and ARM64 (FEX/box64) with ~1 ns overhead on all other Vulkan calls,
   and activates only when running on lavapipe (never on Turnip). */
typedef LONG (*VkUnixDispatchFn)(uint64_t handle, unsigned int code, void *args);
static VkUnixDispatchFn orig_vk_dispatcher;
static CRITICAL_SECTION lvp_queue_cs;
static uint64_t lvp_lock_bits[64];   /* bitset for unix call codes 0..4095 */
static unsigned int lvp_code_props1 = ~0u, lvp_code_props2 = ~0u, lvp_code_props2khr = ~0u;
static unsigned int lvp_code_create_swapchain = ~0u;
static int lvp_spoof_gpu;
static volatile LONG lvp_sync_hits, lvp_spoof_hits, lvp_swapchain_clamps;
static int lvp_sync_done, lvp_sync_hooked, lvp_sync_codes;

static int lvp_spoof_gpu_needed(void)
{
    char buf[16] = "";
    DWORD n = GetEnvironmentVariableA("SD_LVP_SPOOF_GPU", buf, sizeof buf);
    return n > 0 && n < sizeof buf && buf[0] == '1';
}

static void lvp_spoof_props(uint8_t *props)
{
    if (!props) return;
    uint32_t *vendor = (uint32_t *)(props + 8);
    uint32_t *device = (uint32_t *)(props + 12);
    uint32_t *dtype  = (uint32_t *)(props + 16);
    char *name = (char *)(props + 20);
    if (*dtype == 4u || *vendor == 0x10005u || strstr(name, "llvmpipe") != NULL) {
        *dtype = 1u;          /* VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU */
        *vendor = 0x8086u;    /* Intel integrated */
        *device = 0x5917u;
        lstrcpynA(name, "Mesa Vulkan GPU", 256);
        InterlockedIncrement(&lvp_spoof_hits);
    }
}

static LONG lvp_sync_dispatcher(uint64_t handle, unsigned int code, void *args)
{
    /* On SD_LOW_MEMORY=2 + lavapipe (lvp_spoof_gpu), Studio creates 13+ Vulkan swapchains for its
       viewport and dock/dialog widgets, all requesting 3 images (triple-buffered). Clamping minImageCount
       to 2 saves ~33% of swapchain framebuffer RAM/zram; fall back to the original create info if the
       driver rejects it. */
    if (lvp_spoof_gpu && code == lvp_code_create_swapchain && args) {
        const uint8_t *orig_ci = *(const uint8_t **)((uint8_t *)args + 8);
        if (orig_ci && *(const uint32_t *)orig_ci == 1000001000u) {
            uint32_t min_imgs = *(const uint32_t *)(orig_ci + 32);
            if (min_imgs >= 3u && min_imgs <= 8u) {
                uint8_t copy[104];
                memcpy(copy, orig_ci, sizeof copy);
                *(uint32_t *)(copy + 32) = 2u;
                *(const void **)((uint8_t *)args + 8) = copy;
                LONG st = orig_vk_dispatcher(handle, code, args);
                *(const void **)((uint8_t *)args + 8) = orig_ci;
                if (st == 0 && *(int32_t *)((uint8_t *)args + 32) == 0) {
                    InterlockedIncrement(&lvp_swapchain_clamps);
                    return st;
                }
            }
        }
    }
    LONG status;
    if (code < 4096 && (lvp_lock_bits[code >> 6] & (1ULL << (code & 63)))) {
        EnterCriticalSection(&lvp_queue_cs);
        InterlockedIncrement(&lvp_sync_hits);
        status = orig_vk_dispatcher(handle, code, args);
        LeaveCriticalSection(&lvp_queue_cs);
    } else {
        status = orig_vk_dispatcher(handle, code, args);
    }
    if (lvp_spoof_gpu && args) {
        if (code == lvp_code_props1) {
            lvp_spoof_props(*(uint8_t **)((uint8_t *)args + 8));
        } else if (code == lvp_code_props2 || code == lvp_code_props2khr) {
            uint8_t *props2 = *(uint8_t **)((uint8_t *)args + 8);
            if (props2 && *(uint32_t *)(props2 + 0) == 1000059001u)
                lvp_spoof_props(props2 + 16);
        }
    }
    return status;
}

static int lvp_sync_needed(void)
{
    char buf[512] = "";
    DWORD n = GetEnvironmentVariableA("SD_LVP_SYNC", buf, sizeof buf);
    if (n > 0 && n < sizeof buf) return buf[0] != '0';
    n = GetEnvironmentVariableA("VK_ICD_FILENAMES", buf, sizeof buf);
    return n > 0 && n < sizeof buf && strstr(buf, "lvp_icd") != NULL;
}

/* Parse a Wine x86_64 unix-call thunk in winevulkan.dll: one `mov $imm32, %edx` (ba <u32>) before the first
   `call *__wine_unix_call_dispatcher(%rip)` (ff 15 <rel32>) preceding `ret` (c3). */
static int parse_vk_thunk(const unsigned char *fn, void ***out_slot, unsigned int *out_code)
{
    int call_at = -1;
    for (int i = 0; i + 6 <= 128; i++) {
        if (fn[i] == 0xc3) break;
        if (fn[i] == 0xff && fn[i + 1] == 0x15) { call_at = i; break; }
    }
    if (call_at < 5) return 0;
    int32_t rel = 0;
    memcpy(&rel, fn + call_at + 2, 4);
    void **slot = (void **)(fn + call_at + 6 + (intptr_t)rel);
    int found = 0;
    unsigned int code = 0;
    for (int i = 0; i + 5 <= call_at; i++) {
        if (fn[i] == 0xba) {
            uint32_t imm = 0;
            memcpy(&imm, fn + i + 1, 4);
            if (imm < 4096) { code = imm; found++; }
        }
    }
    if (found != 1) return 0;
    *out_slot = slot;
    *out_code = code;
    return 1;
}

static int lvp_sync_install(void)
{
    if (lvp_sync_done) return lvp_sync_hooked;
    if (!lvp_sync_needed()) { lvp_sync_done = 1; return 0; }
    int want_spoof = lvp_spoof_gpu_needed();
    HMODULE vk = GetModuleHandleW(L"winevulkan.dll");
    if (!vk && want_spoof) vk = LoadLibraryW(L"winevulkan.dll");
    if (!vk) return 0;   /* retry lazily once DXVK loads winevulkan.dll */
    static const char *const targets[] = {
        "vkQueueSubmit", "vkQueueSubmit2", "vkQueuePresentKHR", "vkQueueWaitIdle", "vkDeviceWaitIdle",
        "vkResetQueryPool", "vkDestroyQueryPool", "vkGetQueryPoolResults", "vkDestroyPipeline"
    };
    void **common_slot = NULL;
    uint64_t bits[64] = {0};
    int count = 0, got_submit = 0, got_reset = 0;
    for (size_t i = 0; i < sizeof targets / sizeof *targets; i++) {
        /* Under native Vulkan (SD_LVP_SPOOF_GPU=1), vkQueuePresentKHR calls Win32 WSI on Qt's HWND;
           holding lvp_queue_cs across it can AB-BA deadlock with MainThread. Keep it locked for DXVK. */
        if (want_spoof && i == 2) continue;
        const unsigned char *fn = (const unsigned char *)(void *)GetProcAddress(vk, targets[i]);
        void **slot = NULL;
        unsigned int code = 0;
        if (!fn || !parse_vk_thunk(fn, &slot, &code)) continue;
        if (!common_slot) common_slot = slot;
        else if (slot != common_slot) { lvp_sync_done = 1; return 0; }
        bits[code >> 6] |= 1ULL << (code & 63);
        count++;
        if (i == 0) got_submit = 1;
        if (i == 5) got_reset = 1;
    }
    if (!common_slot || !*common_slot || !got_submit || !got_reset) {
        if (common_slot && !*common_slot) return 0;   /* dispatcher not populated yet */
        lvp_sync_done = 1;
        return 0;
    }
    if (want_spoof) {
        static const char *const prop_names[3] = {
            "vkGetPhysicalDeviceProperties", "vkGetPhysicalDeviceProperties2", "vkGetPhysicalDeviceProperties2KHR"
        };
        unsigned int *prop_out[3] = { &lvp_code_props1, &lvp_code_props2, &lvp_code_props2khr };
        for (int i = 0; i < 3; i++) {
            const unsigned char *fn = (const unsigned char *)(void *)GetProcAddress(vk, prop_names[i]);
            void **slot = NULL;
            unsigned int code = 0;
            if (fn && parse_vk_thunk(fn, &slot, &code) && slot == common_slot)
                *prop_out[i] = code;
        }
        {
            const unsigned char *fn = (const unsigned char *)(void *)GetProcAddress(vk, "vkCreateSwapchainKHR");
            void **slot = NULL;
            unsigned int code = 0;
            if (fn && parse_vk_thunk(fn, &slot, &code) && slot == common_slot)
                lvp_code_create_swapchain = code;
        }
        lvp_spoof_gpu = (lvp_code_props1 != ~0u || lvp_code_props2 != ~0u);
    }
    InitializeCriticalSection(&lvp_queue_cs);
    memcpy(lvp_lock_bits, bits, sizeof lvp_lock_bits);
    orig_vk_dispatcher = (VkUnixDispatchFn)*common_slot;
    MemoryBarrier();
    DWORD old = 0;
    if (VirtualProtect(common_slot, sizeof *common_slot, PAGE_READWRITE, &old)) {
        InterlockedExchangePointer((volatile PVOID *)common_slot, (void *)lvp_sync_dispatcher);
        VirtualProtect(common_slot, sizeof *common_slot, old, &old);
        lvp_sync_hooked = 1;
        lvp_sync_codes = count;
    }
    lvp_sync_done = 1;
    return lvp_sync_hooked;
}

static void *script_editor_at(int x, int y)
{
    if (!qt_find_children || !qt_widget_meta || !qt_null_string || !qt_list_null) return NULL;
    void *panels[64];
    int n = document_panels(panels, 64);
    for (int i = 0; i < n; i++) {
        int r[4];
        if (!panel_bounds(panels[i], r) || x < r[0] || x >= r[0] + r[2]
                || y < r[1] || y >= r[1] + r[3]) continue;
        void *root = qtn_widget(panels[i]);
        if (qt_metacast_obj(root, "StudioScriptEditor")) return root;
        const void *any = qt_null_string;
        ListData *list = (ListData *)qt_list_null;
        qt_find_children(root, &any, qt_widget_meta, &list, 1);
        void *editor = NULL;
        for (int k = list->begin; k < list->end && !editor; k++)
            if (qt_metacast_obj(list->array[k], "StudioScriptEditor")) editor = list->array[k];
        list_release(list);
        if (editor) return editor;
    }
    return NULL;
}

/* QPlainTextEdit counts lines. Keep the partial line clipped by the parent during a drag,
   then settle on the nearest line when the sender finishes (zero delta). */
static void plain_scroll(void *plain, void *bar, int dy)
{
    static void *last;
    static int offset, top;
    if (!qt_frame_geometry || !qt_set_geometry || !qt_cursor_rect || !qt_slider_max) return;
    int cursor[4], frame[4];
    qt_cursor_rect(plain, cursor);
    qt_frame_geometry(plain, frame);
    int line = max(1, cursor[3] - cursor[1] + 1);
    if (plain != last || frame[1] != top - offset) {
        last = plain;
        top = frame[1];
        offset = 0;
    }
    int pixels = offset - dy;
    if (!dy) pixels = offset >= (line + 1) / 2 ? line : 0;
    int lines = pixels >= 0 ? pixels / line : -((-pixels + line - 1) / line);
    int target = qt_slider_value(bar) + lines;
    offset = target < 0 || target >= qt_slider_max(bar) ? 0 : pixels - lines * line;
    qt_slider_set(bar, target);
    if (frame[1] != top - offset) {
        frame[1] = top - offset;
        qt_set_geometry(plain, frame);
    }
}

/* Commands that need no list of Studio's windows (only main_window, a window they are given, or none). */
static int needs_windows(const char *cmd)
{
    static const char *const without[] = {"idle ", "framecap ", "imfocus", "scriptpan ", "scriptzoom ", "caret ", "scrollby ", "moveto ", "closewin ",
                                          "assistsize ", "popupat ", "tabfit ", "modeless ", "qchecked ", "hide 0",
                                          "wheel ", "settheme "};
    if (!strncmp(cmd, "hide 1", 6) && hide_menus) return 0;   /* already on: nothing to look for */
    for (size_t i = 0; i < sizeof without / sizeof *without; i++)
        if (!strncmp(cmd, without[i], strlen(without[i]))) return 0;
    return 1;
}

/* imfocus: Qt's focus object asked for Qt::ImEnabled (resolve()). */
typedef void *(*FocusObjectFn)(void);
typedef void (*QueryCtorFn)(void *, int);
typedef void *(*QueryValueFn)(const void *, void *, int);
typedef char (*SendEventFn)(void *, void *);
typedef char (*VariantBoolFn)(const void *);
typedef void (*VariantDtorFn)(void *);
typedef void (*QueryDtorFn)(void *);
static FocusObjectFn im_focus_object;
static QueryCtorFn im_query_ctor;
static QueryValueFn im_query_value;
static QueryDtorFn im_query_dtor;
static SendEventFn im_send_event;
static VariantBoolFn im_variant_bool;
static VariantDtorFn im_variant_dtor;

/* A Win32 file dialog: Wine's comdlg32 (Open or Save As) is a #32770 window with a shell view in it. Plugins and Studio
   open these themselves (the Terrain Editor's Import, StudioService:PromptImportFiles); fill.py has Android's picker
   answer them ("filedialog XID"). */
static BOOL CALLBACK find_shell_view(HWND c, LPARAM found)
{
    char cls[64] = "";
    GetClassNameA(c, cls, sizeof cls);
    if (!strcmp(cls, "SHELLDLL_DefView")) { *(int *)found = 1; return FALSE; }
    return TRUE;
}

/* Its list of file types: the ComboBox whose text names patterns ("Allowed files (*.png *.jpg)"). */
typedef struct { WCHAR text[256]; } FileTypes;
static BOOL CALLBACK find_file_types(HWND c, LPARAM data)
{
    char cls[64] = "";
    WCHAR text[256] = {0};
    GetClassNameA(c, cls, sizeof cls);
    if (strcmp(cls, "ComboBox") || !GetWindowTextW(c, text, 256) || !wcsstr(text, L"*.")) return TRUE;
    wcscpy(((FileTypes *)data)->text, text);
    return FALSE;
}

/* Never retain a pointer from the earlier read, or replay a stale selection as a click.
   QMenu's accessible children refer to QActions which can be shared by several menus. */
static int invoke_control(HWND hwnd, unsigned id)
{
    DWORD pid = 0;
    if (!id || !qt_access_by_id || !qt_single_shot || !IsWindowVisible(hwnd)) return 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != GetCurrentProcessId()) return 0;
    void *root = qt_find((uintptr_t)hwnd);
    void *iface = root ? qt_access_by_id(id) : NULL;
    if (!iface) return 0;
    uint64_t state = 0;
    VCALL(iface, V_STATE, StateFn)(iface, &state);
    if (state & ((1ULL << ST_DISABLED) | (1ULL << ST_INVISIBLE))) return 0;
    void *obj = VCALL(iface, V_OBJECT, ObjectFn)(iface);
    void *button = qt_metacast_obj(obj, "QAbstractButton");
    void *menu = qt_metacast_obj(root, "QMenu");
    if (menu && qt_metacast_obj(obj, "QAction")) {
        void *list = iface_of(hwnd);
        int count = list ? VCALL(list, V_CHILDCOUNT, CountFn)(list) : 0;
        int i = 0;
        while (i < count && VCALL(list, V_CHILD, ChildFn)(list, i) != iface) i++;
        if (i == count || !qt_action_enabled || !qt_action_visible || !qt_action_enabled(obj) || !qt_action_visible(obj)) return 0;
        if (qt_metacast_obj(obj, "QWidgetAction")) {
            button = qt_metacast_obj(widget_action_widget(obj, menu), "QAbstractButton");
        } else if (qt_action_menu && qt_action_menu(obj)) {
            if (!qt_menu_active) return 0;
            qt_menu_active(menu, obj);
            return 1;
        } else {
            if (!queue_action(obj)) return 0;
            for (void *m = menu; m; m = qt_metacast_obj(qt_parent(m), "QMenu"))
                qt_single_shot(0, m, "1close()");
            return 1;
        }
    }
    if (!button || !inside(button, root) || !qt_widget_enabled || !qt_widget_enabled(button)) return 0;
    qt_single_shot(0, button, "1click()");
    return 1;
}

static void run(const char *cmd)
{
    outlen = 0;
    out[0] = 0;
    if (needs_windows(cmd) && !windows_fresh) find_windows();
    if (!strcmp(cmd, "read")) {
        int shown = 0;
        emit("{\"menus\":[");
        for (int i = 0; i < nwindows; i++) {
            /* (A menu is a WS_POPUP window: the accessibility interface of every other one was asked for nothing.) */
            if (!popup_candidate(windows[i])) continue;
            void *iface = iface_of(windows[i]);
            if (!iface || VCALL(iface, V_ROLE, RoleFn)(iface) != ROLE_POPUPMENU) continue;
            RECT r;
            GetWindowRect(windows[i], &r);
            emit("%s{\"hwnd\":%llu,\"rect\":[%ld,%ld,%ld,%ld],\"items\":[", shown ? "," : "",
                 (unsigned long long)(uintptr_t)windows[i], r.left, r.top, r.right - r.left, r.bottom - r.top);
            emit_children(iface, &r);
            emit("]}");
            shown++;
        }
        POINT c = {0};
        GetCursorPos(&c);
        emit("],\"cursor\":[%ld,%ld]}\n", c.x, c.y);
    } else if (!strcmp(cmd, "menubar")) {
        void *root = main_window ? iface_of(main_window) : NULL, *bar = root ? find_menubar(root) : NULL;
        emit("{\"items\":[");
        if (bar) emit_children(bar, NULL);
        emit("]}\n");
    } else if (!strcmp(cmd, "dismissmenus")) {
        int closed = 0;
        for (int i = 0; i < nwindows && qt_single_shot; i++) {
            if (!popup_candidate(windows[i])) continue;
            void *menu = qt_metacast_obj(qt_find((uintptr_t)windows[i]), "QMenu");
            if (menu) {
                qt_single_shot(0, menu, "1close()");
                closed++;
            }
        }
        emit("{\"ok\":%s}\n", closed ? "true" : "false");
    } else if (!strncmp(cmd, "invoke ", 7)) {
        unsigned long long hwnd;
        unsigned id;
        int ok = sscanf(cmd + 7, "%llu %u", &hwnd, &id) == 2 && invoke_control((HWND)(uintptr_t)hwnd, id);
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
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
        void *menu = menubar_menu(cmd + 13);
        int at[2] = {0, 0};
        int ok = menu && qt_menu_popup;
        if (ok) qt_menu_popup(menu, at, NULL);
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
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
                list_release(list);
            }
            emit("]}");
        }
        emit("]}\n");
    } else if (!strncmp(cmd, "framecap ", 9)) {
        /* framecap N: Studio's frame rate capped at N (1-240), 0 = no cap; "?" only asks. Answers whether the hooks
           are in (bit 1 the dispatcher, bit 2 the swap chain) and the presents counted since the last "?". */
        int fps = -1;
        if (cmd[9] != '?') fps = atoi(cmd + 9);
        int hooked = cap_install();
        if (fps >= 0) InterlockedExchange(&cap_interval_us, fps >= 1 && fps <= 240 ? 1000000 / fps : 0);
        /* (Only "?" takes the count: the app's own resends of the cap must not reset it under a measurement.) */
        emit("{\"ok\":%s,\"hooked\":%d,\"cap\":%ld,\"presents\":%ld}\n", hooked ? "true" : "false", hooked,
             cap_interval_us ? 1000000 / cap_interval_us : 0,
             fps < 0 ? InterlockedExchange(&cap_presents, 0) : cap_presents);
    } else if (!strcmp(cmd, "imfocus")) {
        /* imfocus: whether the focus is on something that takes typed text (a Luau TextBox in a plugin window, the
           Assistant's chat box...): Qt's focus object asked for Qt::ImEnabled, as Qt's own Windows input context
           asks before it lets an IME type there. The app shows Android's keyboard for it. */
        /* (The functions are resolved once, in resolve(): the app asks this every 60 ms while a finger is down.) */
        FocusObjectFn focus_object = im_focus_object;
        QueryCtorFn query_ctor = im_query_ctor;
        QueryValueFn query_value = im_query_value;
        QueryDtorFn query_dtor = im_query_dtor;
        SendEventFn send_event = im_send_event;
        VariantBoolFn variant_bool = im_variant_bool;
        VariantDtorFn variant_dtor = im_variant_dtor;
        HWND f = GetFocus();
        char cls[128] = "";
        if (f) GetClassNameA(f, cls, sizeof cls);
        void *obj = focus_object ? focus_object() : NULL;
        const void *meta = obj ? ((const void *(*)(const void *))((*(void ***)obj)[0]))(obj) : NULL;
        int enabled = -1;
        /* QAbstractItemView (QTreeWidget / PropertiesWidget::RobloxPropertiesTreeWidget, QListView, QTableView...)
           answers Qt::ImEnabled=true whenever the current row has Qt::ItemIsEditable (so desktop Qt can start
           AnyKeyPressed editing), even with no editor open—summoning Android's keyboard after picking a Properties
           dropdown option, toggling a checkbox, or picking a BrickColor. Actual text/number edits focus a child
           editor widget (QLineEdit, QSpinBox, editable QComboBox...), which is not a QAbstractItemView. */
        void *(*cast)(void *, const char *) = obj ? (void *(*)(void *, const char *))((*(void ***)obj)[1]) : NULL;
        if (cast && cast(obj, "QAbstractItemView")) {
            enabled = 0;
        } else if (obj && query_ctor && query_value && query_dtor && send_event && variant_bool && variant_dtor) {
            /* QInputMethodQueryEvent is 40 bytes in Qt 5.15 (QEvent 24, queries 4, a QVector); room to spare. */
            unsigned char ev[128] __attribute__((aligned(16))) = {0};
            unsigned char var[32] __attribute__((aligned(16))) = {0};
            query_ctor(ev, 0x1);   /* Qt::ImEnabled */
            send_event(obj, ev);
            query_value(ev, var, 0x1);
            enabled = variant_bool(var) ? 1 : 0;
            variant_dtor(var);
            query_dtor(ev);
        }
        int fr[4] = {0, 0, -1, -1};
        if (obj && qt_query) {
            void *iface = qt_query(obj);
            if (iface) VCALL(iface, V_RECT, RectFn)(iface, fr);
        }
        if ((fr[2] < fr[0] || fr[3] < fr[1]) && f) {
            RECT wr;
            if (GetWindowRect(f, &wr)) {
                fr[0] = wr.left; fr[1] = wr.top; fr[2] = wr.right - 1; fr[3] = wr.bottom - 1;
            }
        }
        if (fr[2] >= fr[0] && fr[3] >= fr[1])
            emit("{\"hwnd\":%llu,\"wclass\":\"%s\",\"qclass\":\"%s\",\"enabled\":%d,\"rect\":[%d,%d,%d,%d]}\n",
                 (unsigned long long)(uintptr_t)f, cls, meta && qt_class_name ? qt_class_name(meta) : "", enabled,
                 fr[0], fr[1], fr[2] - fr[0] + 1, fr[3] - fr[1] + 1);
        else
            emit("{\"hwnd\":%llu,\"wclass\":\"%s\",\"qclass\":\"%s\",\"enabled\":%d}\n",
                 (unsigned long long)(uintptr_t)f, cls, meta && qt_class_name ? qt_class_name(meta) : "", enabled);
    } else if (!strcmp(cmd, "wins")) {
        /* Debugging: every visible top-level window of Studio's: Win32 style, extended style, class, rectangle, Qt
           class, accessibility role, and whether it counts as a popup for "read"/"popups" (popup_candidate). */
        emit("{\"main\":%llu,\"windows\":[", (unsigned long long)(uintptr_t)main_window);
        for (int i = 0; i < nwindows; i++) {
            HWND h = windows[i];
            char cls[128] = "";
            RECT r = {0};
            GetClassNameA(h, cls, sizeof cls);
            GetWindowRect(h, &r);
            void *w = qt_find ? qt_find((uintptr_t)h) : NULL;
            const void *meta = w ? ((const void *(*)(const void *))((*(void ***)w)[0]))(w) : NULL;
            void *iface = iface_of(h);
            emit("%s{\"hwnd\":%llu,\"style\":\"0x%08lx\",\"exstyle\":\"0x%08lx\",\"class\":\"%s\",\"qt\":\"%s\","
                 "\"role\":%d,\"rect\":[%ld,%ld,%ld,%ld],\"candidate\":%s}", i ? "," : "",
                 (unsigned long long)(uintptr_t)h, (unsigned long)GetWindowLongW(h, GWL_STYLE),
                 (unsigned long)GetWindowLongW(h, GWL_EXSTYLE), cls, meta && qt_class_name ? qt_class_name(meta) : "",
                 iface ? VCALL(iface, V_ROLE, RoleFn)(iface) : -1, r.left, r.top, r.right - r.left, r.bottom - r.top,
                 popup_candidate(h) ? "true" : "false");
        }
        emit("]}\n");
    } else if (!strncmp(cmd, "winfo ", 6)) {
        /* Debugging: winfo HWND: the window's Qt class, its size limits and its Win32 children. */
        unsigned long long id = 0;
        HWND h = sscanf(cmd + 6, "%llu", &id) == 1 ? (HWND)(uintptr_t)id : NULL;
        void *w = h && IsWindow(h) && qt_find ? qt_find((uintptr_t)h) : NULL;
        const void *meta = w ? ((const void *(*)(const void *))((*(void ***)w)[0]))(w) : NULL;
        emit("{\"class\":\"%s\"", meta && qt_class_name ? qt_class_name(meta) : "");
        if (w && qt_min_w && qt_min_h && qt_max_w && qt_max_h)
            emit(",\"min\":[%d,%d],\"max\":[%d,%d]", qt_min_w(w), qt_min_h(w), qt_max_w(w), qt_max_h(w));
        emit(",\"children\":[");
        int n = 0;
        for (HWND c = h ? GetWindow(h, GW_CHILD) : NULL; c && n < 32; c = GetWindow(c, GW_HWNDNEXT), n++) {
            char cls[128] = "";
            RECT r = {0};
            GetClassNameA(c, cls, sizeof cls);
            GetWindowRect(c, &r);
            emit("%s[\"%s\",%ld,%ld,%ld,%ld]", n ? "," : "", cls, r.left, r.top, r.right - r.left, r.bottom - r.top);
        }
        emit("]}\n");
    } else if (!strncmp(cmd, "widgets ", 8)) {
        /* Debugging: widgets HWND: every object under that window, its class and (widgets) its rectangle on screen,
           for working out a dialog's layout ("dialogscale" restyles it). */
        unsigned long long id = 0;
        void *root = sscanf(cmd + 8, "%llu", &id) == 1 && qt_find ? qt_find((uintptr_t)id) : NULL;
        emit("{\"objects\":[");
        if (root && qt_find_children && qt_object_meta && qt_class_name && qt_null_string) {
            const void *any = qt_null_string;
            struct { int ref, alloc, begin, end; void *array[1]; } *list = (void *)qt_list_null;
            qt_find_children(root, &any, qt_object_meta, &list, 1);
            int shown = 0;
            for (int k = list->begin; k < list->end && shown < 400; k++) {
                void *o = list->array[k];
                const void *meta = ((const void *(*)(const void *))((*(void ***)o)[0]))(o);
                const char *cls = meta ? qt_class_name(meta) : "?";
                void *iface = qt_query ? qt_query(o) : NULL;
                int r[4] = {0};
                if (iface) VCALL(iface, V_RECT, RectFn)(iface, r);
                emit("%s[\"%s\",%d,%d,%d,%d]", shown++ ? "," : "", cls, r[0], r[1], r[2] - r[0] + 1, r[3] - r[1] + 1);
            }
            list_release(list);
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
                panel = panel_by_name(name, 1);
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
        void *pw = window && qtn_widget_of ? qtn_widget(panel) : NULL;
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
             tool lazypark X Y W H NAME  park for a panel the app has shown; one it never has is closed if
                                     Studio opened it from its saved layout, else left alone (fill.py's heavy
                                     panels: floated at startup the Toolbox made its Creator Store web view, a
                                     WebView2 browser of ~1.4 GB that swapped the POCO F1 for a minute)
             tool dock NAME          back in the main window (desktop mode)
             tool bar H NAME         its own title bar at least H pixels tall, its text larger to match (dragged
                                     with a finger); dragged, it no longer docks into the main window
           NAME is the caption's start: Properties is "Properties - Part "Baseplate"" with a selection. */
        char op[12] = {0}, name[128] = {0}, lower_name[128] = {0};
        int x = 0, y = 0, w = 0, h = 0, n = 0, lazy = 0;
        int fresh = !strncmp(cmd + 5, "float ", 6);   /* a plugin's panel: Studio closes it with the plugin */
        if (!strncmp(cmd + 5, "show ", 5) || fresh) {
            n = sscanf(cmd + (fresh ? 11 : 10), "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "show");
        } else if (!strncmp(cmd + 5, "splitpos ", 9)) {
            /* tool splitpos Y TOP|BOTTOM: move the Qtitan::DockPanelSplitter between TOP and BOTTOM
               directly to screen coordinate Y via Qt events (deterministic, no Wine/X11 hover races). */
            n = sscanf(cmd + 14, "%d %127[^\n]", &y, name) == 2;
            char *bar = n ? strchr(name, '|') : NULL;
            if (bar) {
                *bar = 0;
                snprintf(lower_name, sizeof lower_name, "%s", bar + 1);
            } else {
                n = 0;
            }
            strcpy(op, "splitpos");
        } else if (!strncmp(cmd + 5, "bar ", 4)) {
            n = sscanf(cmd + 9, "%d %127[^\n]", &h, name) == 2;
            strcpy(op, "bar");
        } else if (!strncmp(cmd + 5, "font ", 5)) {
            n = sscanf(cmd + 10, "%d %127[^\n]", &h, name) == 2;
            strcpy(op, "font");
        } else if (!strncmp(cmd + 5, "move ", 5)) {
            n = sscanf(cmd + 10, "%d %d %127[^\n]", &x, &y, name) == 3;
            strcpy(op, "move");
        } else if (!strncmp(cmd + 5, "park ", 5)) {
            n = sscanf(cmd + 10, "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "park");
        } else if (!strncmp(cmd + 5, "combine ", 8)) {
            /* tool combine X Y W H TOP|BOTTOM: BOTTOM docked under TOP in TOP's window (Studio's own split, as a
               panel dropped on another's lower edge), that window then X, Y, W x H. The app's Explorer over
               Properties, both in the one window it shows. */
            n = sscanf(cmd + 13, "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            char *bar = n ? strchr(name, '|') : NULL;
            if (bar) {
                *bar = 0;
                snprintf(lower_name, sizeof lower_name, "%s", bar + 1);
            } else {
                n = 0;
            }
            strcpy(op, "combine");
        } else if (!strncmp(cmd + 5, "size ", 5)) {
            n = sscanf(cmd + 10, "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "size");
        } else if (!strncmp(cmd + 5, "split ", 6)) {
            n = sscanf(cmd + 11, "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "split");
        } else if (!strncmp(cmd + 5, "lazypark ", 9)) {
            n = sscanf(cmd + 14, "%d %d %d %d %127[^\n]", &x, &y, &w, &h, name) == 5;
            strcpy(op, "park");
            lazy = 1;
        } else {
            n = sscanf(cmd + 5, "%7s %127[^\n]", op, name) == 2;
        }
        void *panels[64], *panel = NULL;
        int count = n ? panel_list(qtn_widget_list, panels, 64) : 0;
        for (int i = 0; i < count && !panel; i++)
            if (caption_starts(panels[i], name)) panel = panels[i];
        /* Or NAME is the objectName of the panel or of a widget inside it (Team Create's chat:
           "teamCreateChatPanel", whatever its caption says in the user's language). */
        void *named = NULL;
        if (!panel && n && !strchr(name, ' ')) {
            named = object_named(name);
            for (int i = 0; named && i < count && !panel; i++)
                if (panel_holds(panels[i], named)) panel = panels[i];
        }
        /* Not a Qtitan panel but a plain QDockWidget (Team Create's chat): floated with Qt's own setFloating. */
        if (!panel && named) {
            void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)named)[1]);
            void *dock = NULL;
            for (void *w = cast(named, "QWidget") && qt_parent ? named : NULL; w && !dock; w = qt_parent(w)) {
                void *(*wcast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)w)[1]);
                if (wcast(w, "QDockWidget")) dock = w;
            }
            if (dock) {
                tool_dock_widget(dock, op, x, y, w, h);
                return;
            }
        }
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
        if (lazy && !app_shown(panel)) {
            /* Never shown by the app: nothing made for it. Open from Studio's saved layout (docked beside the 3D
               view, or floating), it is closed instead: open, it renders (the Toolbox its web view) for nobody.
               Only at the first look in this Studio (fill.py's first park, as the place opens): later an open one is
               the app's, opened from its tab a moment before the tab's "tool show" (closed then, the tab stayed
               black; POCO F1, 2026-11-21). */
            static void *lazy_seen[16];
            int first = 1, free_at = -1;
            for (int i = 0; i < 16; i++) {
                if (lazy_seen[i] == panel) first = 0;
                if (!lazy_seen[i] && free_at < 0) free_at = i;
            }
            if (first && free_at >= 0) lazy_seen[free_at] = panel;
            int closing = first && shown && qtn_close_panel;
            if (closing) qtn_close_panel(manager, panel);
            emit("{\"ok\":true,\"lazy\":\"%s\"}\n", closing ? "closed" : "skipped");
            return;
        }
        if (!strcmp(op, "combine")) {
            void *lower = NULL;
            for (int i = 0; i < count && !lower; i++)
                if (panels[i] != panel && caption_starts(panels[i], lower_name)) lower = panels[i];
            if (!lower || !qtn_insert_panel) {
                emit("{\"ok\":false,\"combined\":false}\n");
                return;
            }
            /* TOP's window keeps the place and size fill.py made it at (taller than the app's panel size by the tools
               row it covers): resized to X, Y, W x H here, it left a black band under the panels. (X, Y, W, H are only
               used when TOP had no window of its own: docked, it is floated there first.) */
            void *top = qtn_top_window(panel);
            if (!top || docked) {
                int rect[4] = {x, y, x + w - 1, y + h - 1};
                qtn_add_window(manager, panel, rect);
                top = qtn_top_window(panel);
                if (top && qt_set_geometry) qt_set_geometry(top, rect);
            }
            /* Docked under it once (asked again, the same window is only raised). */
            if (top && qtn_top_window(lower) != top)
                qtn_insert_panel(manager, lower, 8 /* Qtitan::BottomDockPanelArea */, panel);
            top = qtn_top_window(panel);
            /* As large as fill.py made BOTTOM's own window (Properties': the room's shape, the tools row's band
               included); TOP's own was made smaller (Explorer 317 x 554 beside Properties' 364 x 635 on the emulator),
               and shown in the room that left a black band under the panels. */
            /* W x H: the app's, the room's shape (it corrects H from the panels' answer, which leaves out the
               window's title bar and edges: as large as TOP's own, Explorer was smaller than the room, a black band
               under the panels). */
            int top_slot = panel_slot(panel);
            if (top && qt_set_geometry && w > 100 && h > 100) {
                int rect[4] = {x, y, x + w - 1, y + h - 1};
                qt_set_geometry(top, rect);
                /* (fill.py remakes it its own size once the app lets go of it: made for another size) */
                if (top_slot >= 0) made_size[top_slot][0] = w, made_size[top_slot][1] = h;
            }
            /* Back at X, Y from wherever "tool hide" put it (Win32 only: Qt still thinks it is at X, Y, so the
               geometry alone left it 28000 px off the screen), as "tool show" does with TOP's frame offset. */
            HWND placed = top && qt_win_id ? (HWND)qt_win_id(top) : NULL;
            if (placed && top_slot >= 0 && frame_off[top_slot].x > -10000)
                SetWindowPos(placed, HWND_TOP, x + frame_off[top_slot].x, y + frame_off[top_slot].y, 0, 0,
                             SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
            else if (placed)
                SetWindowPos(placed, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
            /* BOTTOM's title bar ("Properties - Part ...", its x) put away BEFORE repainting: the app's thin handle
               over the splitter is what moves and separates them, and hiding after RedrawWindow briefly painted a
               stale duplicate Filter Properties bar on the first frame. */
            void *lower_bar = qtn_title_bar ? qtn_title_bar(lower) : NULL;
            if (lower_bar && qt_hide) qt_hide(lower_bar);
            if (top && qt_show) qt_show(top);
            if (top && qt_raise) qt_raise(top);
            HWND combined = top && qt_win_id ? (HWND)qt_win_id(top) : NULL;
            if (combined) RedrawWindow(combined, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
            /* What the app shows: from TOP's panel down to BOTTOM's (the splitter between them included). */
            int a[4], b[4];
            int combined_pair = top && qtn_top_window(lower) == top;
            if (!combined_pair || !stacked_bounds(panel, lower, a, b)) {
                emit("{\"ok\":false,\"combined\":%s}\n", combined_pair ? "true" : "false");
                return;
            }
            emit_stack(a, b);
            return;
        } else if (!strcmp(op, "splitpos")) {
            void *lower = NULL;
            for (int i = 0; i < count && !lower; i++)
                if (panels[i] != panel && caption_starts(panels[i], lower_name)) lower = panels[i];
            void *top = panel ? qtn_top_window(panel) : NULL;
            int a[4], b[4];
            if (!lower || !top || qtn_top_window(lower) != top || !stacked_bounds(panel, lower, a, b)
                    || !qt_find_children || !qt_widget_meta || !qt_null_string || !qt_class_name
                    || !qt_mouse_ctor || !qt_mouse_dtor || !im_send_event) {
                emit("{\"ok\":false}\n");
                return;
            }
            /* Find the visible horizontal Qtitan::DockPanelSplitter widget between TOP and BOTTOM. */
            int gap_y = (a[1] + a[3] + b[1]) / 2;
            const void *any = qt_null_string;
            ListData *list = (ListData *)qt_list_null;
            qt_find_children(top, &any, qt_widget_meta, &list, 1 /* Qt::FindChildrenRecursively */);
            void *splitter = NULL;
            int sr[4] = {0}, best_dist = 100000;
            for (int k = list->begin; k < list->end; k++) {
                void *cw = list->array[k];
                const void *meta = (*(const void *(*)(const void *))(*(void ***)cw)[0])(cw);
                const char *cname = meta ? qt_class_name(meta) : NULL;
                if (!cname || strcmp(cname, "Qtitan::DockPanelSplitter")) continue;
                void *ci = qt_query(cw);
                if (!ci) continue;
                int cr[4] = {0};
                VCALL(ci, V_RECT, RectFn)(ci, cr);
                int cw_w = cr[2] - cr[0] + 1, cw_h = cr[3] - cr[1] + 1;
                if (cw_w <= 40 || cw_h <= 0 || cw_h > cw_w) continue;
                int cy = (cr[1] + cr[3]) / 2;
                int dist = cy > gap_y ? cy - gap_y : gap_y - cy;
                if (dist < best_dist) {
                    best_dist = dist;
                    splitter = cw;
                    memcpy(sr, cr, sizeof sr);
                }
            }
            list_release(list);
            if (!splitter || best_dist > 40) {
                emit("{\"ok\":false,\"splitter\":false}\n");
                return;
            }
            int wr[4] = {0};
            if (qt_frame_geometry) qt_frame_geometry(top, wr);
            int min_y = a[1] + 44, max_y = b[1] + b[3] - 44;
            int ty = y < min_y ? min_y : (y > max_y ? max_y : y);
            double sx = (sr[0] + sr[2]) * 0.5, sy = (sr[1] + sr[3]) * 0.5;
            double wx = wr[0], wy = wr[1];
            POINT old_pt = {0, 0};
            BOOL had_pt = GetCursorPos(&old_pt);
            unsigned char ev[256] __attribute__((aligned(16)));
            QPointF lp0 = { sx - sr[0], sy - sr[1] };
            QPointF wp0 = { sx - wx, sy - wy };
            QPointF gp0 = { sx, sy };
            SetCursorPos((int)sx, (int)sy);
            memset(ev, 0, sizeof ev);
            qt_mouse_ctor(ev, 2 /* MouseButtonPress */, &lp0, &wp0, &gp0, 1 /* Left */, 1 /* Left */, 0);
            im_send_event(splitter, ev);
            qt_mouse_dtor(ev);
            /* Move in 3 steps to ensure Qtitan's drag handler processes motion cleanly. */
            for (int step = 1; step <= 3; step++) {
                double my = sy + (ty - sy) * (step / 3.0);
                QPointF lp = { sx - sr[0], my - sr[1] };
                QPointF wp = { sx - wx, my - wy };
                QPointF gp = { sx, my };
                SetCursorPos((int)sx, (int)my);
                memset(ev, 0, sizeof ev);
                qt_mouse_ctor(ev, 5 /* MouseMove */, &lp, &wp, &gp, 0 /* NoButton */, 1 /* Left */, 0);
                im_send_event(splitter, ev);
                qt_mouse_dtor(ev);
            }
            QPointF lp1 = { sx - sr[0], (double)ty - sr[1] };
            QPointF wp1 = { sx - wx, (double)ty - wy };
            QPointF gp1 = { sx, (double)ty };
            memset(ev, 0, sizeof ev);
            qt_mouse_ctor(ev, 3 /* MouseButtonRelease */, &lp1, &wp1, &gp1, 1 /* Left */, 0 /* NoButton */, 0);
            im_send_event(splitter, ev);
            qt_mouse_dtor(ev);
            if (had_pt) SetCursorPos(old_pt.x, old_pt.y);
            void *lower_bar = qtn_title_bar ? qtn_title_bar(lower) : NULL;
            if (lower_bar && qt_hide) qt_hide(lower_bar);
            HWND combined = qt_win_id ? (HWND)qt_win_id(top) : NULL;
            if (combined) RedrawWindow(combined, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
            if (!stacked_bounds(panel, lower, a, b)) {
                emit("{\"ok\":false,\"combined\":true}\n");
                return;
            }
            emit_stack(a, b);
            return;
        } else if (!strcmp(op, "size")) {
            /* tool size X Y W H NAME: NAME's own window made W x H at X, Y (the app's landscape side pane: tall and
               narrow, where fill.py made it the room's shape). Recorded as made for that size, so fill.py's next park
               makes it its own size again once the app lets go of it. */
            int slot = panel_slot(panel);
            if (docked && w > 100 && h > 100) {
                /* Docked into the main window (Qtitan put it back there when the other panel left their shared
                   window): its own window again first. */
                int rect[4] = {x, y, x + w - 1, y + h - 1};
                qtn_add_window(manager, panel, rect);
            }
            void *top = qtn_top_window(panel);
            ok = top && top != main_widget && qt_set_geometry && w > 100 && h > 100;
            if (ok) {
                int rect[4] = {x, y, x + w - 1, y + h - 1};
                qt_set_geometry(top, rect);
                HWND placed = qt_win_id ? (HWND)qt_win_id(top) : NULL;
                RECT cur;
                if (placed && slot >= 0 && frame_off[slot].x > -10000)
                    SetWindowPos(placed, HWND_TOP, x + frame_off[slot].x, y + frame_off[slot].y, 0, 0,
                                 SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
                else if (placed && GetWindowRect(placed, &cur) && (cur.left <= OFF_SCREEN / 2 || cur.left >= AWAY_X - 100))
                    SetWindowPos(placed, HWND_TOP, x, y, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
                /* Starting in landscape, Explorer can be sized by the rail before
                   its first background park. Remember that independent window too,
                   or the first portrait park tears it down and floats it again. */
                if (slot < 0 && placed && !strcmp(name, "Explorer")
                        && single_dock(panels, count, panel, top) && GetWindowRect(placed, &cur)
                        && abs(cur.left - x) <= 16 && abs(cur.top - y) <= 48) {
                    for (int i = 0; i < 8 && slot < 0; i++)
                        if (!painted_panels[i]) painted_panels[slot = i] = panel;
                    if (slot >= 0) {
                        frame_off[slot].x = cur.left - x;
                        frame_off[slot].y = cur.top - y;
                    }
                }
                if (slot >= 0) made_size[slot][0] = w, made_size[slot][1] = h;
                if (qt_show) qt_show(top);
                if (qt_raise) qt_raise(top);
                if (placed) {
                    SetWindowPos(placed, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
                    RedrawWindow(placed, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
                }
            }
        } else if (!strcmp(op, "split")) {
            /* tool split X Y W H NAME: NAME out of the window it shares (tool combine), in a window of its own at X, Y,
               W x H: its place in the panel strip again. */
            ok = w > 100 && h > 100;
            if (ok) {
                int rect[4] = {x, y, x + w - 1, y + h - 1};
                qtn_add_window(manager, panel, rect);
                void *top = qtn_top_window(panel);
                if (top && qt_set_geometry) qt_set_geometry(top, rect);
                if (top && qt_show) qt_show(top);
            }
        } else if (!strcmp(op, "docking") || !strcmp(op, "nodock")) {
            /* tool docking NAME / tool nodock NAME: Qtitan's docking by dragging on or off for the whole manager
               ("tool bar" turns it off while the app floats panels). On, a panel dragged by its title bar shows Qtitan's
               dock markers: how the app's own Explorer/Properties combining was matched to them. */
            if (qtn_set_allow_docking) qtn_set_allow_docking(manager, op[0] == 'd' && op[1] == 'o' && op[2] == 'c');
            ok = qtn_set_allow_docking != NULL;
        } else if (!strcmp(op, "close")) {   /* tool close NAME: closed, as its window's close button does */
            if (qtn_close_panel) qtn_close_panel(manager, panel);
            ok = qtn_close_panel != NULL;
        } else if (!strcmp(op, "state")) {   /* tool state NAME: whether the Qtitan panel is visible and docked */
            emit("{\"ok\":true,\"shown\":%s,\"docked\":%s}\n", shown ? "true" : "false", docked ? "true" : "false");
            return;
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
                list_release(list);
            }
        } else if (!strcmp(op, "font")) {
            /* tool font PX NAME: the panel's text drawn at PX pixels (its own style sheet "* { font-size }"; Qt lays
               its rows out again for it). The same size again does nothing: fill.py repeats it at every park, and
               each new style sheet re-polishes the whole panel. For Output, also set QFont pixel size on child
               widgets because Qt item/log views ignore inherited stylesheet font-size when a QFont is set. */
            ok = h >= 5 && h <= 96 && qt_set_style_sheet && qt_from_utf8;
            char css[512];
            snprintf(css, sizeof css, "* { font-size: %dpx; }\n", h);
            if (ok && qt_style_sheet) {
                char old[512] = "";
                void *str = NULL;
                qt_style_sheet(widget, &str);
                const unsigned short *u = qt_utf16(&str);
                if (u && *u) WideCharToMultiByte(CP_UTF8, 0, (const WCHAR *)u, -1, old, sizeof old, NULL, NULL);
                qt_string_dtor(&str);
                if (!strcmp(old, css)) ok = 2;
            }
            if (ok == 1) {
                void *str = NULL;
                qt_from_utf8(&str, css, -1);
                qt_set_style_sheet(widget, &str);
                qt_string_dtor(&str);
                if (!strcmp(name, "Output")) {
                    set_font_pixels(widget, h);
                    if (qt_find_children && qt_widget_meta && qt_null_string) {
                        const void *any = qt_null_string;
                        ListData *list = (ListData *)qt_list_null;
                        qt_find_children(widget, &any, qt_widget_meta, &list, 1 /* Qt::FindChildrenRecursively */);
                        for (int k = list->begin; k < list->end; k++)
                            set_font_pixels(list->array[k], h);
                        list_release(list);
                    }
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
            /* Rotation changes both dimensions. Moving a painted panel without resizing
               left Assistant at landscape width in its portrait slot. */
            int resize = slot >= 0 && painted && !sized;
            if (slot >= 0) made_size[slot][0] = w, made_size[slot][1] = h;   /* made (again) for it below if not */
            RECT away;
            if (hwnd && painted && IsWindowVisible(hwnd) && GetWindowRect(hwnd, &away)) {
                /* (Also one already shown: the strip moves when the screen changes size.) */
                /* Moved away by "tool hide" (or made away by "tool park"): at X, Y (the panel strip), on top. */
                if (frame_off[slot].x > -10000 && resize && own && qt_set_geometry) {
                    int rect[4] = {x, y, x + w - 1, y + h - 1};
                    qt_set_geometry(own, rect);
                    SetWindowPos(hwnd, HWND_TOP, x + frame_off[slot].x, y + frame_off[slot].y, 0, 0,
                                 SWP_NOSIZE | SWP_NOACTIVATE);
                    RedrawWindow(hwnd, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
                } else if (frame_off[slot].x > -10000) {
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
            RECT shown_at;
            if (shown_hwnd && GetWindowRect(shown_hwnd, &shown_at)
                    && (shown_at.left <= OFF_SCREEN / 2 || shown_at.left >= AWAY_X - 100))
                SetWindowPos(shown_hwnd, HWND_TOP, x, y, 0, 0, SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW);
            if (shown_hwnd) RedrawWindow(shown_hwnd, NULL, NULL, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
        } else if (!strcmp(op, "park") && app_shown(panel) && hwnd && own && qt_set_geometry && w > 100 && h > 100
                   && panel_slot(panel) >= 0 && frame_off[panel_slot(panel)].x > -10000
                   && own != main_widget && IsWindowVisible(hwnd)
                   && (made_size[panel_slot(panel)][0] != w || made_size[panel_slot(panel)][1] != h)
                   && single_dock(panels, count, panel, own) && GetWindowRect(hwnd, &wnd_away)) {
            /* A rotation changes width too. Re-floating an existing dock briefly
               places a gray Qtitan window over the viewport and relayouts Studio.
               Keep hidden docks off-screen and visible ones in the current strip.
               If Qt refuses the width, the next park's window_off_size check
               still repairs a restored window with stale minimum constraints. */
            int slot = panel_slot(panel);
            int away = IS_AWAY(wnd_away.left) || wnd_away.left <= OFF_SCREEN / 2;
            int ax = away ? wnd_away.left - frame_off[slot].x : x;
            int ay = away ? wnd_away.top - frame_off[slot].y : y;
            int rect[4] = {ax, ay, ax + w - 1, ay + h - 1};
            qt_set_geometry(own, rect);
            made_size[slot][0] = w;
            made_size[slot][1] = h;
        } else if (!strcmp(op, "park") && app_shown(panel) && !(hwnd && w > 100 && h > 100 && panel_slot(panel) >= 0
                   && (made_size[panel_slot(panel)][0] != w || made_size[panel_slot(panel)][1] != h))
                   && !window_off_size(hwnd, w, h)) {
            /* Made already: left alone, unless it was made for another size (the phone turned). Still moved (not
               remade) to X, Y when it is elsewhere on the screen: the strip moves when the X screen is re-fitted
               (the tools row shown or hidden), and a panel the app had shown stayed in the old place, its edge
               inside Studio's window, where the app's crop of the 3D view showed it (a dark bar on the right). */
            (void)wnd_away;
            int slot = panel_slot(panel);
            RECT at;
            if (hwnd && slot >= 0 && frame_off[slot].x > -10000 && GetWindowRect(hwnd, &at) && at.left < AWAY_X - 100
                    && (at.left != x + frame_off[slot].x || at.top != y + frame_off[slot].y))
                SetWindowPos(hwnd, NULL, x + frame_off[slot].x, y + frame_off[slot].y, 0, 0,
                             SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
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
        if (cmd[6] == 'p' && cmd[12] == '=') {
            emit("{\"ok\":%s}\n", press_plugin_named(cmd + 13) ? "true" : "false");
            return;
        }
        void *plugins = plugins_menu();
        if (plugins && qt_menu_about_to_show) qt_menu_about_to_show(plugins);
        if (!plugins && cmd[6] != 'p' && qt_object_name && qt_action_text && qt_utf16) {
            emit_plugin_toolbars();   /* no Plugins menu in this Studio: from the buttons' own actions */
            return;
        }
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
            emit("{\"ok\":%s}\n", queue_action(action) ? "true" : "false");
            return;
        }
        emit("{\"items\":[");
        emit_actions(plugins, -1, NULL);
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
        emit("{\"ok\":%s,\"enabled\":%s,\"found\":%s}\n", queue_action(action) ? "true" : "false",
             enabled ? "true" : "false", action ? "true" : "false");
    } else if (!strcmp(cmd, "pluginactions") || !strncmp(cmd, "pluginaction ", 13)) {
        /* pluginactions: every plugin action (PluginQAction, built-in plugins' too), whether or not a menu or toolbar
           shows it: {"actions":[{"name":objectName,"text":..,"checked":b|null}]}.
           pluginaction SUFFIX: the one whose objectName ends with SUFFIX pressed, as menupress does (Studio's
           Assistant: its own action opens and closes its panel; no menu of the mobile layout has it): {"ok":b}. */
        collect_plugin_actions();
        int list = cmd[12] == 's';
        const char *want = list ? "" : cmd + 13;
        size_t wn = strlen(want);
        void *found = NULL;
        if (list) emit("{\"actions\":[");
        for (int i = 0, shown = 0; i < nplugin_actions && !found; i++) {
            void *name = NULL;
            qt_object_name(plugin_actions[i], &name);
            const unsigned short *s = qt_utf16(&name);
            size_t len = 0;
            while (s && s[len]) len++;
            if (list) {
                emit("%s{\"name\":", shown++ ? "," : "");
                emit_utf16(s);
                void *text = NULL;
                if (qt_action_text) qt_action_text(plugin_actions[i], &text);
                emit(",\"text\":");
                emit_utf16(qt_action_text ? qt_utf16(&text) : NULL);
                if (qt_action_text) qt_string_dtor(&text);
                int checkable = qt_action_checkable && qt_action_checked && qt_action_checkable(plugin_actions[i]);
                emit(",\"checked\":%s}", checkable ? (qt_action_checked(plugin_actions[i]) ? "true" : "false") : "null");
            } else if (wn && len >= wn) {
                size_t k = 0;
                while (k < wn && s[len - wn + k] == (unsigned char)want[k]) k++;
                if (k == wn) found = plugin_actions[i];
            }
            qt_string_dtor(&name);
        }
        if (list) {
            emit("]}\n");
        } else {
            int ok = queue_action(found);
            emit("{\"ok\":%s,\"found\":%s}\n", ok ? "true" : "false", found ? "true" : "false");
        }
    } else if (!strncmp(cmd, "qactions ", 9) || !strncmp(cmd, "qaction ", 8)) {
        /* qactions TEXT: every object under Studio's windows whose objectName, or action text, contains TEXT (ASCII,
           any case): {"found":[{"name":..,"text":..|null,"action":b,"checked":b|null}]} (at most 64).
           qaction NAME: the QAction whose objectName or text is NAME pressed, as menupress does: {"ok":b}. */
        int list = cmd[7] == 's';
        const char *want = cmd + (list ? 9 : 8);
        size_t wn = strlen(want);
        /* Exact object names avoid converting every action's label on every tap. */
        void *found = !list && wn >= 6 && !strcmp(want + wn - 6, "Action") ? action_named(want) : NULL;
        int shown = 0;
        if (list) emit("{\"found\":[");
        for (int w = 0; w < nwindows && !found && wn && qt_find && qt_find_children && qt_object_meta && qt_object_name
                && qt_null_string; w++) {
            void *root = qt_find((uintptr_t)windows[w]);
            if (!root) continue;
            const void *any = qt_null_string;
            ListData *objs = (ListData *)qt_list_null;
            qt_find_children(root, &any, qt_object_meta, &objs, 1 /* Qt::FindChildrenRecursively */);
            for (int k = objs->begin; k < objs->end && !found && shown < 64; k++) {
                void *o = objs->array[k];
                void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)o)[1]);
                int is_action = cast(o, "QAction") != NULL;
                void *name = NULL, *text = NULL;
                qt_object_name(o, &name);
                if (is_action && qt_action_text) qt_action_text(o, &text);
                const unsigned short *fields[2] = {qt_utf16(&name), is_action && qt_action_text ? qt_utf16(&text) : NULL};
                int match = 0;
                for (int f = 0; f < 2 && !match; f++) {
                    const unsigned short *s = fields[f];
                    size_t len = 0;
                    while (s && s[len]) len++;
                    for (size_t at = 0; !match && s && at + wn <= len; at++) {
                        if (!list && at) break;   /* qaction: the whole name only */
                        size_t i = 0;
                        while (i < wn && s[at + i] < 0x80 && tolower(s[at + i]) == tolower((unsigned char)want[i])) i++;
                        match = i == wn && (list || len == wn);
                    }
                }
                if (match && list) {
                    emit("%s{\"name\":", shown++ ? "," : "");
                    emit_utf16(fields[0]);
                    emit(",\"text\":");
                    if (fields[1]) emit_utf16(fields[1]); else emit("null");
                    int checkable = is_action && qt_action_checkable && qt_action_checked && qt_action_checkable(o);
                    emit(",\"action\":%s,\"checked\":%s}", is_action ? "true" : "false",
                         checkable ? (qt_action_checked(o) ? "true" : "false") : "null");
                } else if (match && is_action) {
                    found = o;
                }
                qt_string_dtor(&name);
                if (is_action && qt_action_text) qt_string_dtor(&text);
            }
            list_release(objs);
        }
        if (list) {
            emit("]}\n");
        } else {
            int ok = queue_action(found);
            emit("{\"ok\":%s,\"found\":%s}\n", ok ? "true" : "false", found ? "true" : "false");
        }
    } else if (!strncmp(cmd, "qchecked ", 9)) {
        /* qchecked NAME: the QAction with exactly that objectName: {"found":b,"checked":b|null} (null: not checkable). */
        void *a = action_named(cmd + 9);
        int checkable = a && qt_action_checkable && qt_action_checked && qt_action_checkable(a);
        emit("{\"found\":%s,\"checked\":%s}\n", a ? "true" : "false",
             checkable ? (qt_action_checked(a) ? "true" : "false") : "null");
    } else if (!strcmp(cmd, "popups")) {
        /* Studio's popups up now other than menus (Explorer's Insert Object list, from its "+"; put in its panel,
           studio_widget_move): {"popups":[[x,y,w,h]]}. The app shows them with the panel. */
        emit("{\"popups\":[");
        int shown = 0, brick = 0;
        for (int i = 0; i < nwindows; i++) {
            HWND h = windows[i];
            RECT r;
            if (h == popup_hwnd || !IsWindowVisible(h) || !is_popup(h) || !GetWindowRect(h, &r) || r.left <= OFF_SCREEN / 2
                    || r.right - r.left < 40 || r.bottom - r.top < 40)
                continue;
            /* The Properties BrickColor popup extends outside its panel. Let the touch
               plugin open its existing palette instead. Leave other popups alone. */
            void *widget = qt_find ? qt_find((uintptr_t)h) : NULL;
            const void *meta = widget ? ((const void *(*)(const void *))((*(void ***)widget)[0]))(widget) : NULL;
            if (meta && qt_class_name && qt_hide && !strcmp(qt_class_name(meta), "ColorPickerPopup")) {
                qt_hide(widget);
                brick = 1;
                continue;
            }
            emit("%s[%ld,%ld,%ld,%ld]", shown++ ? "," : "", r.left, r.top, r.right - r.left, r.bottom - r.top);
        }
        emit("],\"texttaps\":%d,\"brickcolor\":%d}\n", text_taps, brick);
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
                    || caption_starts(panels[i], "Output") || caption_starts(panels[i], "Assistant")
                    || caption_starts(panels[i], "Toolbox") || caption_starts(panels[i], "Asset Manager")
                    || caption_starts(panels[i], "Comments")) continue;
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
        /* (Of same-named documents, one still in Studio's window counts: it is the one to float.) */
        void *panel = panel_by_name(cmd + 9, 1);
        int found = panel != NULL, floating = panel && !panel_docked(panel);
        emit("{\"found\":%s,\"floating\":%s}\n", found ? "true" : "false", floating ? "true" : "false");
    } else if (!strncmp(cmd, "showplace ", 10)) {
        void *floated = script_window_panel();
        void *top = floated && qtn_top_window ? qtn_top_window(floated) : NULL;
        void *place = panel_by_name(cmd + 10, 0);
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
        void *pw = place && qtn_widget_of ? qtn_widget(place) : NULL;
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
    } else if (!strcmp(cmd, "frame")) {
        /* frame: Wine's window frames (title bars, borders, the caption X) dark and flat, in Studio's colours, the
           caption in Builder Sans. Wine 11 draws frames the classic way, from system colours and the non-client
           metrics, not from the theme's pictures, so this is what restyles them. Applied for the whole prefix (and
           saved in its registry, SPIF_UPDATEINIFILE), live: Wine redraws every frame. Wine's own dialogs follow
           the same colours (light text on dark). Run once a Studio start; repeating it changes nothing. */
        static const int elements[] = {
            COLOR_SCROLLBAR, COLOR_BACKGROUND, COLOR_ACTIVECAPTION, COLOR_INACTIVECAPTION, COLOR_MENU, COLOR_WINDOW,
            COLOR_WINDOWFRAME, COLOR_MENUTEXT, COLOR_WINDOWTEXT, COLOR_CAPTIONTEXT, COLOR_ACTIVEBORDER,
            COLOR_INACTIVEBORDER, COLOR_APPWORKSPACE, COLOR_HIGHLIGHT, COLOR_HIGHLIGHTTEXT, COLOR_BTNFACE,
            COLOR_BTNSHADOW, COLOR_GRAYTEXT, COLOR_BTNTEXT, COLOR_INACTIVECAPTIONTEXT, COLOR_BTNHIGHLIGHT,
            COLOR_3DDKSHADOW, COLOR_3DLIGHT, COLOR_INFOTEXT, COLOR_INFOBK, COLOR_HOTLIGHT,
            COLOR_GRADIENTACTIVECAPTION, COLOR_GRADIENTINACTIVECAPTION, COLOR_MENUHILIGHT, COLOR_MENUBAR};
        const COLORREF bar = RGB(43, 45, 51), deep = RGB(31, 32, 37), text = RGB(230, 230, 232),
                       white = RGB(255, 255, 255), blue = RGB(51, 95, 255);
        /* (The 3D edge colours are the bar's own: the caption's X box and other classic edges draw flat.) */
        const COLORREF colors[] = {
            bar, deep, bar, bar, bar, deep,
            RGB(70, 72, 80), text, text, white, bar,
            bar, deep, blue, white, bar,
            bar, RGB(140, 142, 150), white, RGB(170, 172, 180), bar,
            bar, bar, text, bar, blue,
            bar, bar, blue, bar};
        int n = (int)(sizeof elements / sizeof elements[0]), changed = 0;
        for (int i = 0; i < n; i++)
            if (GetSysColor(elements[i]) != colors[i]) changed = 1;
        if (changed) SetSysColors(n, elements, colors);
        /* Builder Sans from the installed Studio (this process's folder), for the captions. */
        static int fonts;   /* (added once a Studio process: each add is another reference to it) */
        WCHAR font[MAX_PATH + 64] = {0};
        if (!fonts && GetModuleFileNameW(NULL, font, MAX_PATH)) {
            WCHAR *slash = wcsrchr(font, L'\\');
            if (slash) {
                wcscpy(slash + 1, L"content\\fonts\\BuilderSans-Medium.otf");
                fonts = AddFontResourceExW(font, 0, NULL);
            }
        }
        NONCLIENTMETRICSW ncm;
        memset(&ncm, 0, sizeof ncm);
        ncm.cbSize = sizeof ncm;
        int metrics = 0;
        if (SystemParametersInfoW(SPI_GETNONCLIENTMETRICS, sizeof ncm, &ncm, 0)) {
            int before = ncm.iCaptionHeight;
            /* A little taller than the theme's bar (a finger's), the text kept at its size, not bold. */
            int want = (int)(abs(ncm.lfCaptionFont.lfHeight) * 2.2 + 0.5);
            if (want > ncm.iCaptionHeight) ncm.iCaptionHeight = want;
            if (fonts && (wcscmp(ncm.lfCaptionFont.lfFaceName, L"Builder Sans Medium") || ncm.lfCaptionFont.lfWeight != FW_NORMAL
                          || ncm.iCaptionHeight != before)) {
                wcscpy(ncm.lfCaptionFont.lfFaceName, L"Builder Sans Medium");
                ncm.lfCaptionFont.lfWeight = FW_NORMAL;
                wcscpy(ncm.lfSmCaptionFont.lfFaceName, L"Builder Sans Medium");
                ncm.lfSmCaptionFont.lfWeight = FW_NORMAL;
                metrics = SystemParametersInfoW(SPI_SETNONCLIENTMETRICS, sizeof ncm, &ncm,
                                                SPIF_UPDATEINIFILE | SPIF_SENDCHANGE) ? 1 : -1;
            }
        }
        emit("{\"ok\":true,\"colors\":%s,\"font\":%d,\"metrics\":%d,\"caption\":%d}\n", changed ? "true" : "false",
             fonts, metrics, ncm.iCaptionHeight);
    } else if (!strncmp(cmd, "dialog ", 7)) {
        int w = 0, h = 0;
        HWND best = NULL;
        long best_score = -1;
        unsigned long want_xid = 0;
        if (sscanf(cmd + 7, "%d %d %lu", &w, &h, &want_xid) >= 2)
            for (int i = 0; i < nwindows; i++) {
                RECT r;
                if (!GetWindowRect(windows[i], &r)) continue;
                /* By its X window when the caller knows it: by size alone a floating panel of about the
                   dialog's size was read in its place. (Also what stands in for the main window: Roblox's "out of
                   date" message comes up before there is one.) */
                if (want_xid && (unsigned long)(uintptr_t)GetPropA(windows[i], "__wine_x11_whole_window") == want_xid) {
                    best = windows[i];
                    break;
                }
                if (windows[i] == main_window) continue;
                long score = labs((r.right - r.left) - w) + labs((r.bottom - r.top) - h);
                if (best_score < 0 || score < best_score) { best = windows[i]; best_score = score; }
            }
        /* That X window is no shown Win32 window (a dialog closed, which Wine leaves on the X screen for a moment): not
           some other window far from its size instead (a panel, read as Studio Settings when it was shown again). */
        if (want_xid && best_score > 24 && best
                && (unsigned long)(uintptr_t)GetPropA(best, "__wine_x11_whole_window") != want_xid)
            best = NULL;
        void *iface = best ? iface_of(best) : NULL;
        if (!iface) {
            emit("{}\n");
            return;
        }
        WCHAR title[512] = {0};
        RECT r;
        GetWindowTextW(best, title, 512);
        GetWindowRect(best, &r);
        /* Its Qt class: a message (RbxQt::PopupMessageBox, QMessageBox) is not laid out as a window to work in,
           whatever its size (fill.py/studiodialogs.py scale_command). For a floated Qtitan::DockWindow whose Win32
           title is just "RobloxStudio", expose its dock panel's caption (e.g. "Import Queue") so dialog profiles can
           match it cleanly. */
        void *dw = qt_find ? qt_find((uintptr_t)best) : NULL;
        const void *dm = dw ? ((const void *(*)(const void *))((*(void ***)dw)[0]))(dw) : NULL;
        const char *qcls = (dm && qt_class_name) ? qt_class_name(dm) : NULL;
        if (qcls && !strcmp(qcls, "Qtitan::DockWindow") && (!title[0] || !wcscmp(title, L"RobloxStudio"))
                && qtn_widget_list && qtn_top_window && qtn_caption) {
            void *panels[64];
            int count = panel_list(qtn_widget_list, panels, 64);
            for (int i = 0; i < count; i++) {
                if (qtn_top_window(panels[i]) != dw) continue;
                const void *cap = qtn_caption(panels[i]);
                const unsigned short *text = cap ? qt_utf16(cap) : NULL;
                if (text && text[0]) {
                    size_t k = 0;
                    for (; k < 511 && text[k]; k++) title[k] = (WCHAR)text[k];
                    title[k] = 0;
                    break;
                }
            }
        }
        emit("{\"hwnd\":%llu,\"title\":", (unsigned long long)(uintptr_t)best);
        emit_utf16((const unsigned short *)title);
        emit(",\"rect\":[%ld,%ld,%ld,%ld]", r.left, r.top, r.right - r.left, r.bottom - r.top);
        if (qcls) emit(",\"qclass\":\"%s\"", qcls);
        if (qcls && !strcmp(qcls, "QColorDialog")) emit_color_layout(dw);
        RECT c;
        POINT origin = {0, 0};
        if (GetClientRect(best, &c) && ClientToScreen(best, &origin) && c.right > 0 && c.bottom > 0)
            emit(",\"client\":[%ld,%ld,%ld,%ld]", origin.x, origin.y, c.right, c.bottom);
        /* Studio Settings, and the Assistant's own settings (its "..." menu, Settings: API keys, MCP servers, skills):
           the app shows each as a tab of its own, not as a dialog over the place. "tab" names which. */
        if (qt_find && settings_parts(qt_find((uintptr_t)best)).tree) emit(",\"settings\":true,\"tab\":\"studio\"");
        else if (!wcscmp(title, L"Assistant Settings")) {
            assist_dialog = best;
            emit(",\"settings\":true,\"tab\":\"assistant\"");
        }
        emit(",\"text\":[");
        dialog_items(iface, ROLE_STATICTEXT, 0);
        emit("],\"buttons\":[");
        dialog_items(iface, ROLE_PUSHBUTTON, 0);
        emit("],\"checks\":[");
        dialog_items(iface, ROLE_CHECKBOX, 0);
        emit("]}\n");
    } else if (!strncmp(cmd, "filedialog ", 11)) {
        /* filedialog XID: {"file":true,"hwnd":H,"xid":X,"title":...,"ok":"&Open","types":"Allowed files (*.png *.jpg)"} when
           that X window is a Win32 file dialog, else {"file":false}. With XID == 0, finds any visible top-level Win32
           file dialog (including one parked off-screen by hidefiledialog). */
        unsigned long xid = strtoul(cmd + 11, NULL, 10);
        HWND h = NULL;
        char cls[64] = "";
        int shell = 0;
        if (xid) {
            for (int i = 0; i < nwindows && !h; i++)
                if ((unsigned long)(uintptr_t)GetPropA(windows[i], "__wine_x11_whole_window") == xid) h = windows[i];
            if (h) {
                GetClassNameA(h, cls, sizeof cls);
                EnumChildWindows(h, find_shell_view, (LPARAM)&shell);
            }
        } else {
            for (int i = 0; i < nwindows && !h; i++) {
                if (GetWindowLongW(windows[i], GWL_STYLE) & WS_CHILD) continue;
                cls[0] = 0;
                GetClassNameA(windows[i], cls, sizeof cls);
                if (strcmp(cls, "#32770")) continue;
                shell = 0;
                EnumChildWindows(windows[i], find_shell_view, (LPARAM)&shell);
                if (shell) {
                    h = windows[i];
                    xid = (unsigned long)(uintptr_t)GetPropA(h, "__wine_x11_whole_window");
                }
            }
        }
        if (!h || strcmp(cls, "#32770") || !shell) {
            emit("{\"file\":false}\n");
            return;
        }
        WCHAR title[256] = {0}, ok[64] = {0};
        FileTypes types = {{0}};
        GetWindowTextW(h, title, 256);
        GetDlgItemTextW(h, IDOK, ok, 64);
        EnumChildWindows(h, find_file_types, (LPARAM)&types);
        emit("{\"file\":true,\"hwnd\":%llu,\"xid\":%lu,\"title\":", (unsigned long long)(uintptr_t)h, xid);
        emit_utf16((const unsigned short *)title);
        emit(",\"ok\":");
        emit_utf16((const unsigned short *)ok);
        emit(",\"types\":");
        emit_utf16((const unsigned short *)types.text);
        emit("}\n");
    } else if (!strncmp(cmd, "filecancel ", 11)) {
        HWND h = (HWND)(uintptr_t)strtoull(cmd + 11, NULL, 10);
        DWORD pid = 0;
        int shell = 0;
        if (h && IsWindowVisible(h)) GetWindowThreadProcessId(h, &pid);
        if (pid == GetCurrentProcessId()) EnumChildWindows(h, find_shell_view, (LPARAM)&shell);
        HWND cancel = shell ? GetDlgItem(h, IDCANCEL) : NULL;
        int ok = cancel && PostMessageW(h, WM_COMMAND, MAKEWPARAM(IDCANCEL, BN_CLICKED), (LPARAM)cancel);
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
    } else if (!strncmp(cmd, "textslot ", 9)) {
        /* Output's selection toolbar. Do not run a global Paste on a scene selection. */
        void *w = qt_focus();
        const char *slot = !strcmp(cmd + 9, "copy") ? "1copy()" : !strcmp(cmd + 9, "paste") ? "1paste()" :
                           !strcmp(cmd + 9, "selectAll") ? "1selectAll()" : NULL;
        int ok = slot && qt_single_shot && (qt_metacast_obj(w, "QPlainTextEdit") ||
                 qt_metacast_obj(w, "QTextEdit") || qt_metacast_obj(w, "QLineEdit"));
        if (ok) qt_single_shot(0, w, slot);
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
    } else if (!strncmp(cmd, "filesubmit ", 11)) {
        /* filesubmit HWND PATH: a Win32 Open/Save dialog answered without being on screen: PATH (UTF-8) put in its
           "File name:" box (cmb13, or edt1 in the old style) and its OK button pressed. fill.py keeps the dialog off
           the screen meanwhile; typed with XTest it had to be clicked first, and so shown (POCO, 2026-11-28).
           {"ok":b,"field":ID} */
        unsigned long long id = 0;
        int at = 0;
        HWND h = sscanf(cmd + 11, "%llu %n", &id, &at) >= 1 && at ? (HWND)(uintptr_t)id : NULL;
        DWORD pid = 0;
        if (h && IsWindow(h)) GetWindowThreadProcessId(h, &pid);
        HWND field = NULL;
        int field_id = 0;
        if (pid == GetCurrentProcessId()) {
            static const int ids[] = {0x47c, 0x480};   /* cmb13, edt1 */
            for (int i = 0; i < 2 && !field; i++)
                if ((field = GetDlgItem(h, ids[i]))) field_id = ids[i];
        }
        WCHAR path[1024] = {0};
        int ok = field && MultiByteToWideChar(CP_UTF8, 0, cmd + 11 + at, -1, path, 1024) > 1;
        if (ok) {
            SetWindowTextW(field, path);
            ok = PostMessageW(h, WM_COMMAND, MAKEWPARAM(IDOK, BN_CLICKED), (LPARAM)GetDlgItem(h, IDOK));
        }
        emit("{\"ok\":%s,\"field\":%d}\n", ok ? "true" : "false", field_id);
    } else if (!strncmp(cmd, "dialogscale ", 12)) {
        /* dialogscale HWND PX MAXW MAXH [W H]: the dialog's text and buttons drawn at PX pixels (Qt lays the dialog out
           again for it), the dialog no wider or taller than MAXW x MAXH (or made W x H: a large one, Studio Settings,
           in the shape of the app's area, laid out for a phone: settings_layout), then centred where it was. Once a
           dialog. */
        unsigned long long id = 0;
        int px = 0, maxw = 0, maxh = 0, want_w = 0, want_h = 0, ok = 0, seen = 0, free_slot = -1;
        HWND h = NULL;
        if (sscanf(cmd + 12, "%llu %d %d %d %d %d", &id, &px, &maxw, &maxh, &want_w, &want_h) >= 2)
            h = (HWND)(uintptr_t)id;
        for (int i = 0; i < 16; i++) {
            if (scaled_dialogs[i] && !IsWindow(scaled_dialogs[i])) scaled_dialogs[i] = NULL;
            if (h && scaled_dialogs[i] == h) seen = 1;
            if (!scaled_dialogs[i] && free_slot < 0) free_slot = i;
        }
        void *widget = h && IsWindow(h) && qt_find ? qt_find((uintptr_t)h) : NULL;
        /* Never a dock panel's window (Explorer, Properties, Output, a plugin's): one fill.py took for a dialog for a
           moment as Studio started got the dialog's style sheet, its title bar in a 30-pixel font for good. */
        if (widget && qtn_widget_list && qtn_top_window && qt_win_id) {
            void *panels[64];
            int n = panel_list(qtn_widget_list, panels, 64);
            for (int i = 0; i < n && widget; i++) {
                void *own = qtn_top_window(panels[i]);
                if (own && (HWND)qt_win_id(own) == h) widget = NULL;
            }
        }
        RECT before;
        if (widget && !seen && px >= 8 && px <= 96 && qt_set_style_sheet && qt_from_utf8 && qt_adjust_size
                && GetWindowRect(h, &before)) {
            dialog_sheet(widget, px);
            qt_adjust_size(widget);
            RECT after;
            if (want_w > 100 && want_h > 100 && qt_widget_resize) {
                int size[2] = {want_w, want_h};
                qt_widget_resize(widget, size);
                settings_layout(widget, px, want_w, want_h);
                if (!settings_parts(widget).tree) fonts_everywhere(widget, px);
            } else if (GetWindowRect(h, &after) && qt_widget_resize && maxw > 0 && maxh > 0
                    && (after.right - after.left > maxw || after.bottom - after.top > maxh)) {
                int size[2] = {after.right - after.left > maxw ? maxw : after.right - after.left,
                               after.bottom - after.top > maxh ? maxh : after.bottom - after.top};
                qt_widget_resize(widget, size);
            }
            if (qt_widget_move && GetWindowRect(h, &after)) {
                int at[2] = {(before.left + before.right) / 2 - (after.right - after.left) / 2,
                             (before.top + before.bottom) / 2 - (after.bottom - after.top) / 2};
                if (at[0] < 0) at[0] = 0;
                if (at[1] < 0) at[1] = 0;
                qt_widget_move(widget, at);
            }
            if (free_slot >= 0) scaled_dialogs[free_slot] = h;
            ok = 1;
        }
        /* Studio Settings no longer modal: the app keeps it as a tab of its own, and the user goes to Explorer,
           Properties or the place and back with it still open (fill.py moves it off the screen meanwhile). Its exec()
           loop runs on; Qt's modal state is only its list of modal windows, which blocked input to every other window,
           and the widget's modality (set while shown, Qt only applies it on the next show: hideModalWindow takes it off
           that list now). Each time it is shown: Studio keeps the dialog, hidden, and exec() makes it modal again. */
        if (widget && want_w > 100 && settings_parts(widget).tree && qt_set_modality && qt_window_handle && qt_hide_modal) {
            void *window = qt_window_handle(widget);
            qt_set_modality(widget, 0 /* Qt::NonModal */);
            if (window) qt_hide_modal(window);
            EnableWindow(main_window, TRUE);
        }
        RECT r = {0};
        if (h && IsWindow(h)) GetWindowRect(h, &r);
        emit("{\"ok\":%s,\"seen\":%s,\"rect\":[%ld,%ld,%ld,%ld]}\n", ok ? "true" : "false", seen ? "true" : "false",
             r.left, r.top, r.right - r.left, r.bottom - r.top);
    } else if (!strncmp(cmd, "objinfo ", 8)) {
        /* objinfo NAME (debugging): the object with that objectName, its class and its widget parents' classes,
           and which of the dock panels (if any) holds it: {"class":..,"parents":[..],"panel":N|-1}. */
        void *obj = object_named(cmd + 8);
        const char *(*class_name)(const void *) = (const char *(*)(const void *))(void *)GetProcAddress(
            GetModuleHandleW(L"Qt5Core.dll"), "?className@QMetaObject@@QEBAPEBDXZ");
        emit("{\"found\":%s", obj ? "true" : "false");
        if (obj && class_name) {
            const void *(*meta)(const void *) = (const void *(*)(const void *))((*(void ***)obj)[0]);
            emit(",\"class\":\"%s\",\"parents\":[", class_name(meta(obj)));
            void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)obj)[1]);
            int k = 0;
            for (void *w = cast(obj, "QWidget") && qt_parent ? qt_parent(obj) : NULL; w && k < 12; w = qt_parent(w), k++) {
                const void *(*m)(const void *) = (const void *(*)(const void *))((*(void ***)w)[0]);
                emit("%s\"%s\"", k ? "," : "", class_name(m(w)));
            }
            void *panels[64];
            int n = panel_list(qtn_widget_list, panels, 64), at = -1;
            for (int i = 0; i < n && at < 0; i++) if (panel_holds(panels[i], obj)) at = i;
            emit("],\"panels\":%d,\"panel\":%d", n, at);
        }
        emit("}\n");
    } else if (!strncmp(cmd, "wheel ", 6)) {
        /* wheel X Y DELTA: a mouse wheel turn of DELTA (120 a notch; less is part of one) at screen point X,Y, posted
           to the window there. X can only turn the wheel a whole notch, and a notch is 100 px of a Luau panel's
           ScrollingFrame (the Toolbox, the Asset Manager): a finger dragging there moved it 5.5 times as far, in
           jumps. Parts of a notch let the app scroll it as far as the finger goes. */
        POINT pt = {0, 0};
        int delta = 0, mode = 2;
        HWND at = NULL;
        if (sscanf(cmd + 6, "%ld %ld %d %d", &pt.x, &pt.y, &delta, &mode) >= 3 && delta) {
            at = WindowFromPoint(pt);
            /* As Windows (and Wine) deliver a wheel: to the window with the keyboard focus on Studio's UI thread, which
               Qt passes on to the window under the cursor. Posted to the window under the point, Qt dropped it. */
            if (at && mode >= 1) {
                GUITHREADINFO gti = {sizeof gti};
                DWORD tid = GetWindowThreadProcessId(at, NULL);
                HWND root = GetAncestor(at, GA_ROOT);
                if (mode == 1) at = root;
                else if (mode >= 2 && GetGUIThreadInfo(tid, &gti) && gti.hwndFocus) at = gti.hwndFocus;
                else at = root;
            }
            SetCursorPos(pt.x, pt.y);
        }
        if (at && mode == 4) {
            /* As input, the way a wheel turn arrives from X (Wine's own path): Studio took no posted wheel message. */
            INPUT in = {0};
            in.type = INPUT_MOUSE;
            in.mi.dwFlags = MOUSEEVENTF_WHEEL;
            in.mi.mouseData = (DWORD)delta;
            SendInput(1, &in, sizeof in);
        } else if (at) {
            WPARAM wp = MAKEWPARAM(0, (short)delta);
            LPARAM lp = MAKELPARAM(pt.x, pt.y);
            if (mode == 3) SendMessageTimeoutW(at, WM_MOUSEWHEEL, wp, lp, SMTO_ABORTIFHUNG, 500, NULL);
            else PostMessageW(at, WM_MOUSEWHEEL, wp, lp);
        }
        emit("{\"ok\":%s,\"hwnd\":%lu}\n", at ? "true" : "false", (unsigned long)(uintptr_t)at);
    } else if (!strncmp(cmd, "scriptpan ", 10) || !strncmp(cmd, "scriptzoom ", 11)) {
        /* scriptpan X Y DX [DY] or scriptzoom X Y STEPS. Resolve at the touch origin, independent of focus. */
        int zoom = cmd[6] == 'z', x, y, dx, dy = 0, moved = 0, ok = 0;
        int fields = sscanf(cmd + (zoom ? 11 : 10), "%d %d %d %d", &x, &y, &dx, &dy);
        void *editor = fields >= 3 ? script_editor_at(x, y) : NULL;
        void *area = qt_metacast_obj(editor, "QAbstractScrollArea");
        void *plain = qt_metacast_obj(editor, "QPlainTextEdit");
        if (area && zoom) {
            void *text = plain ? plain : qt_metacast_obj(editor, "QTextEdit");
            SetIntFn resize = plain ? qt_plain_zoom : qt_text_zoom;
            if (text && resize && dx >= -8 && dx <= 8) {
                resize(text, dx);
                ok = 1;
            }
        } else if (area && qt_hscrollbar && qt_vscrollbar && qt_slider_value && qt_slider_set) {
            void *bar = fields == 4 ? qt_vscrollbar(area) : qt_hscrollbar(area);
            if (bar) {
                int was = qt_slider_value(bar);
                int delta = fields == 4 ? dy : dx;
                delta = max(-30000, min(30000, delta));
                if (fields == 4 && plain) plain_scroll(plain, bar, delta);
                else qt_slider_set(bar, was - delta);
                moved = qt_slider_value(bar) - was;
                ok = 1;
            }
        }
        emit("{\"ok\":%s,\"moved\":%d,\"plain\":%d}\n", ok ? "true" : "false", moved, plain != NULL);
    } else if (!strncmp(cmd, "caret ", 6)) {
        /* caret X Y: the text cursor of the script editor at screen point X,Y, on the screen: {"rect":[X,Y,W,H]}, or {}. */
        int x, y, r[4] = {0}, at[2] = {0};
        void *plain = sscanf(cmd + 6, "%d %d", &x, &y) == 2 ? qt_metacast_obj(script_editor_at(x, y), "QPlainTextEdit") : NULL;
        void *port = plain && qt_cursor_rect && qt_viewport && qt_map_to_global ? qt_viewport(plain) : NULL;
        if (port) {
            qt_cursor_rect(plain, r);
            qt_map_to_global(port, at, r);   /* (a QRect starts with its top left QPoint) */
            emit("{\"rect\":[%d,%d,%d,%d]}\n", at[0], at[1], r[2] - r[0] + 1, r[3] - r[1] + 1);
        } else emit("{}\n");
    } else if (!strncmp(cmd, "scrollby ", 9)) {
        /* scrollby X Y DY: the scroll area under screen point X,Y (a dialog's list: Beta Features, Studio Settings)
           scrolled by DY pixels, as a finger dragging its content DY down. A wheel notch moved it a whole line at a
           time (a jerk per 18 px of finger); this follows the finger. An item view is made to scroll by pixel first
           (Qt's default is by item). {"ok":b,"moved":N}: ok false when there is no such area (the app uses the
           wheel then). */
        POINT pt = {0, 0};
        int dy = 0, moved = 0, ok = 0;
        if (sscanf(cmd + 9, "%ld %ld %d", &pt.x, &pt.y, &dy) == 3 && qt_find && qt_find_children && qt_widget_meta
                && qt_vscrollbar && qt_slider_value && qt_slider_set && qt_slider_min && qt_slider_max && qt_query
                && qt_from_utf8) {
            HWND at = WindowFromPoint(pt), root = at ? GetAncestor(at, GA_ROOT) : NULL;
            void *top = root ? qt_find((uintptr_t)root) : NULL;
            void *best = NULL;
            long best_area = 0;
            if (top) {
                void *none = NULL;
                qt_from_utf8(&none, "", 0);
                ListData *list = (ListData *)qt_list_null;
                qt_find_children(top, &none, qt_widget_meta, (void *)&list, 1);
                qt_string_dtor(&none);
                for (int k = list->begin; k < list->end; k++) {
                    void *w = list->array[k];
                    void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)w)[1]);
                    if (!cast(w, "QAbstractScrollArea")) continue;
                    void *bar = qt_vscrollbar(w);
                    if (!bar || qt_slider_max(bar) <= qt_slider_min(bar)) continue;
                    void *wi = qt_query(w);
                    if (!wi) continue;
                    int r[4];
                    VCALL(wi, V_RECT, RectFn)(wi, r);
                    long area = (long)(r[2] - r[0] + 1) * (r[3] - r[1] + 1);
                    if (pt.x < r[0] || pt.x > r[2] || pt.y < r[1] || pt.y > r[3] || area <= 0) continue;
                    if (!best || area < best_area) { best = w; best_area = area; }
                }
                list_release(list);
            }
            if (best) {
                void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)best)[1]);
                if (qt_set_vscroll_mode && cast(best, "QAbstractItemView"))
                    qt_set_vscroll_mode(best, 1 /* QAbstractItemView::ScrollPerPixel */);
                void *bar = qt_vscrollbar(best);
                int was = qt_slider_value(bar);
                qt_slider_set(bar, was - dy);   /* (clamped by Qt) */
                moved = qt_slider_value(bar) - was;
                ok = 1;
            }
        }
        emit("{\"ok\":%s,\"moved\":%d}\n", ok ? "true" : "false", moved);
    } else if (!strncmp(cmd, "tabfit ", 7)) {
        /* tabfit HWND PX W H: a window shown as a tab laid out again for a new shape of the app's area (the phone
           turned). dialogscale does a dialog once; this is every time after. */
        unsigned long long id = 0;
        int px = 0, w = 0, h = 0, ok = 0;
        HWND win = sscanf(cmd + 7, "%llu %d %d %d", &id, &px, &w, &h) == 4 ? (HWND)(uintptr_t)id : NULL;
        void *widget = win && win != main_window && IsWindow(win) && qt_find ? qt_find((uintptr_t)win) : NULL;
        if (widget && px >= 8 && px <= 96 && w > 100 && h > 100 && qt_set_style_sheet && qt_from_utf8 && qt_widget_resize) {
            int size[2] = {w, h};
            /* A drop-down list left open through the turn stayed where its field had been, off what the app shows,
               for half a minute: closed with the lay-out. */
            if (!windows_fresh) find_windows();
            for (int i = 0; i < nwindows; i++)
                if (windows[i] != win && is_popup(windows[i])) PostMessageW(windows[i], WM_CLOSE, 0, 0);
            dialog_sheet(widget, px);
            qt_widget_resize(widget, size);
            settings_layout(widget, px, w, h);
            if (!settings_parts(widget).tree) fonts_everywhere(widget, px);
            ok = 1;
        }
        RECT r = {0};
        if (win && IsWindow(win)) GetWindowRect(win, &r);
        emit("{\"ok\":%s,\"rect\":[%ld,%ld,%ld,%ld]}\n", ok ? "true" : "false", r.left, r.top, r.right - r.left, r.bottom - r.top);
    } else if (!strncmp(cmd, "shown ", 6)) {
        /* shown HWND: whether Windows has that window on show (fill.py: a tab's window Studio closed, which X still
           shows). */
        unsigned long long id = 0;
        HWND h = sscanf(cmd + 6, "%llu", &id) == 1 ? (HWND)(uintptr_t)id : NULL;
        emit("{\"shown\":%s}\n", h && IsWindow(h) && IsWindowVisible(h) ? "true" : "false");
    } else if (!strncmp(cmd, "modeless ", 9)) {
        /* modeless HWND: a window the File menu opened, kept as a tab of the app's (fill.py): no longer modal, as Studio
           Settings above, so the user can go to the place or a panel and back with it open. Each time it is shown. */
        unsigned long long id = 0;
        HWND h = sscanf(cmd + 9, "%llu", &id) == 1 ? (HWND)(uintptr_t)id : NULL;
        void *widget = h && h != main_window && IsWindow(h) && qt_find ? qt_find((uintptr_t)h) : NULL;
        int ok = widget && qt_set_modality && qt_window_handle && qt_hide_modal;
        if (ok) {
            void *window = qt_window_handle(widget);
            qt_set_modality(widget, 0 /* Qt::NonModal */);
            if (window) qt_hide_modal(window);
            EnableWindow(main_window, TRUE);
        }
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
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
        int rest = cmd[5] == '1' || cmd[5] == '2', dark = cmd[5] == '2';
        /* The monitor comes back on before the focus; it goes off after it. */
        if (!dark && monitor_off) monitor_power(1);
        if (qt_set_app_state) qt_set_app_state(rest ? QT_APP_INACTIVE : QT_APP_ACTIVE, 1);
        if (dark && !monitor_off) monitor_power(0);
        emit("{\"ok\":%s,\"monitor\":%s}\n", qt_set_app_state ? "true" : "false", monitor_sent ? "true" : "false");
    } else if (!strncmp(cmd, "hide ", 5)) {
        hide_menus = cmd[5] == '1';
        if (hide_menus) hide_all_menus();
        emit("{\"ok\":true}\n");
    } else if (!strncmp(cmd, "assistsize ", 11)) {
        /* The Assistant's Settings dialog made W x H instead of its fixed 720 x 480 (0: off). The hook is installed
           on the first call with W > 0. {"ok":b}: whether the function was found and hooked. */
        int w = 0, h = 0;
        sscanf(cmd + 11, "%d %d", &w, &h);
        g_assist_w = w > 0 && h > 0 ? w : 0;
        g_assist_h = w > 0 && h > 0 ? h : 0;
        if (g_assist_w) {
            install_assist_hook();
            refit_assistant();
        }
        /* ok: the setFixedSize import was found and hooked. calls/hits: setFixedSize calls seen and 720 x 480 ones
           rewritten (for checking, after a Studio update, that the hook still fires). */
        emit("{\"ok\":%s,\"calls\":%ld,\"hits\":%ld}\n", g_assist_target ? "true" : "false",
             (long)g_assist_calls, (long)g_assist_hits);
    } else if (!strcmp(cmd, "audience") || !strcmp(cmd, "audience close")) {
        /* audience: Studio's Manage Audience while it is up (kept away, manage_audience), else 0: {"hwnd":H}. Past the
           X screen, X has no window for it to be found by. audience close: closed now, as its x would (the app's page
           was closed). Closed as soon as it was up, Studio skipped the Team Create reload that follows Publish As. */
        HWND w = audience_window;
        if (w && !(IsWindow(w) && IsWindowVisible(w))) audience_window = w = NULL;
        if (w && cmd[8]) PostMessageW(w, WM_CLOSE, 0, 0);
        emit("{\"hwnd\":%llu}\n", (unsigned long long)(uintptr_t)w);
    } else if (!strncmp(cmd, "closewin ", 9)) {
        unsigned long long id = 0;
        HWND w = sscanf(cmd + 9, "%llu", &id) == 1 ? (HWND)(uintptr_t)id : NULL;
        DWORD pid = 0;
        if (w && IsWindow(w)) GetWindowThreadProcessId(w, &pid);
        int ok = pid == GetCurrentProcessId() && w != main_window && PostMessageW(w, WM_CLOSE, 0, 0);
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
    } else if (!strncmp(cmd, "setcolor ", 9)) {
        /* setcolor HWND R G B: QColorDialog::setCurrentColor, on Studio's UI thread (run() is): the dialog's fields,
           swatch and colour plane follow, as after its own Pick Screen Color. QColor built as Qt 5 lays it out (Rgb
           spec, 16-bit channels), so no QtGui constructor is needed. */
        unsigned long long id = 0;
        int r = 0, g = 0, b = 0, ok = 0;
        static void (*set_color)(void *, const void *);
        if (!set_color)
            set_color = (void (*)(void *, const void *))(void *)GetProcAddress(GetModuleHandleW(L"Qt5Widgets.dll"),
                "?setCurrentColor@QColorDialog@@QEAAXAEBVQColor@@@Z");
        if (sscanf(cmd + 9, "%llu %d %d %d", &id, &r, &g, &b) == 4 && set_color && qt_find
                && r >= 0 && r <= 255 && g >= 0 && g <= 255 && b >= 0 && b <= 255) {
            void *w = qt_find((uintptr_t)id);
            void *(*cast)(void *, const char *) = w ? (void *(*)(void *, const char *))((*(void ***)w)[1]) : NULL;
            void *dialog = cast ? cast(w, "QColorDialog") : NULL;
            if (dialog) {
                struct { int spec; unsigned short alpha, red, green, blue, pad; } color =
                    {1 /* QColor::Rgb */, 0xffff, (unsigned short)(r * 0x101), (unsigned short)(g * 0x101),
                     (unsigned short)(b * 0x101), 0};
                set_color(dialog, &color);
                ok = 1;
            }
        }
        emit("{\"ok\":%s}\n", ok ? "true" : "false");
    } else if (!strncmp(cmd, "titlebar ", 9)) {
        /* titlebar W H | titlebar 0: Studio's own title bar and menus on the screen (desktop mode), or above it (mobile mode). */
        RECT r = {0};
        int w = 0, h = 0, given = sscanf(cmd + 9, "%d %d", &w, &h) == 2 && w >= 200 && h >= 200;
        int on = given || !strcmp(cmd + 9, "0") ? bar_show(given, w, h) : bar_on;
        GetWindowRect(main_window, &r);
        emit("{\"ok\":true,\"on\":%s,\"rect\":[%ld,%ld,%ld,%ld]}\n", on ? "true" : "false", r.left, r.top,
             r.right - r.left, r.bottom - r.top);
    } else if (!strncmp(cmd, "moveto ", 7)) {
        /* moveto HWND X Y: a window moved through Win32 (Studio Settings behind another tab and back, fill.py). Moved
           on the X screen alone, Wine put it back where Win32 had it, and Studio took the move only some 1.5 s later. */
        unsigned long long id = 0;
        int x = 0, y = 0, ok = 0;
        RECT r = {0};
        HWND h = sscanf(cmd + 7, "%llu %d %d", &id, &x, &y) == 3 ? (HWND)(uintptr_t)id : NULL;
        if (h && IsWindow(h))
            ok = SetWindowPos(h, NULL, x, y, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE) && GetWindowRect(h, &r);
        emit("{\"ok\":%s,\"rect\":[%ld,%ld,%ld,%ld]}\n", ok ? "true" : "false", r.left, r.top, r.right - r.left,
             r.bottom - r.top);
    } else if (!strncmp(cmd, "settheme ", 9)) {
        /* settheme [close ]Dark|Light | settheme abort: switch Roblox Studio's live UI theme via
           SettingsDialog::SettingsTreeWidget on the Qt UI thread (no restart needed). With "close", moves the
           dialog off-screen and closes it after applying. "abort" closes any off-screen SettingsDialog and clears
           silent interception if retries timed out. */
        const char *want = cmd + 9;
        int close_after = 0;
        int abort_only = !strcmp(want, "abort");
        if (!abort_only && !strncmp(want, "close ", 6)) {
            close_after = 1;
            want += 6;
        }
        HMODULE widgets = GetModuleHandleW(L"Qt5Widgets.dll");
        HMODULE core = GetModuleHandleW(L"Qt5Core.dll");
        const char *(*cls_name)(const void *) = (const char *(*)(const void *))(void *)GetProcAddress(core, "?className@QMetaObject@@QEBAPEBDXZ");
        int (*tw_count)(const void *) = (int (*)(const void *))(void *)GetProcAddress(widgets, "?topLevelItemCount@QTreeWidget@@QEBAHXZ");
        void *(*tw_top)(const void *, int) = (void *(*)(const void *, int))(void *)GetProcAddress(widgets, "?topLevelItem@QTreeWidget@@QEBAPEAVQTreeWidgetItem@@H@Z");
        int (*ti_ccount)(const void *) = (int (*)(const void *))(void *)GetProcAddress(widgets, "?childCount@QTreeWidgetItem@@QEBAHXZ");
        void *(*ti_child)(const void *, int) = (void *(*)(const void *, int))(void *)GetProcAddress(widgets, "?child@QTreeWidgetItem@@QEBAPEAV1@H@Z");
        void *(*ti_text)(const void *, void *, int) = (void *(*)(const void *, void *, int))(void *)GetProcAddress(widgets, "?text@QTreeWidgetItem@@QEBA?AVQString@@H@Z");
        void (*tw_edit_item)(void *, void *, int) = (void (*)(void *, void *, int))(void *)GetProcAddress(widgets, "?editItem@QTreeWidget@@QEAAXPEAVQTreeWidgetItem@@H@Z");
        int (*cb_find_text)(const void *, const void *, int) = (int (*)(const void *, const void *, int))(void *)GetProcAddress(widgets, "?findText@QComboBox@@QEBAHAEBVQString@@V?$QFlags@W4MatchFlag@Qt@@@@@Z");
        void (*cb_set_index)(void *, int) = (void (*)(void *, int))(void *)GetProcAddress(widgets, "?setCurrentIndex@QComboBox@@QEAAXH@Z");
        void (*cb_act_int)(void *, int) = (void (*)(void *, int))(void *)GetProcAddress(widgets, "?activated@QComboBox@@QEAAXH@Z");
        void (*cb_act_str)(void *, const void *) = (void (*)(void *, const void *))(void *)GetProcAddress(widgets, "?activated@QComboBox@@QEAAXAEBVQString@@@Z");
        HWND dlg_hwnd = NULL;
        void *dlg = NULL;
        if (cls_name && qt_find) {
            for (HWND h = GetTopWindow(NULL); h; h = GetWindow(h, GW_HWNDNEXT)) {
                DWORD pid = 0;
                GetWindowThreadProcessId(h, &pid);
                if (pid != GetCurrentProcessId() || !IsWindowVisible(h)) continue;
                void *w = qt_find((uintptr_t)h);
                if (!w) continue;
                const void *(*gm)(const void *) = (const void *(*)(const void *))((*(void ***)w)[0]);
                const void *mo = gm(w);
                if (mo && !strcmp(cls_name(mo), "SettingsDialog::RobloxSettingsDialog")) {
                    dlg_hwnd = h;
                    dlg = w;
                    if (close_after) SetWindowPos(h, NULL, AUDIENCE_AWAY_X, 0, 0, 0, SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
                    break;
                }
            }
        }
        int found = dlg != NULL;
        if (abort_only) {
            if (dlg_hwnd && IsWindow(dlg_hwnd)) PostMessageW(dlg_hwnd, WM_CLOSE, 0, 0);
            silent_settings_until = 0;
            emit("{\"ok\":true,\"found\":%s,\"aborted\":true}\n", found ? "true" : "false");
        } else {
        /* Arm silent off-screen interception before Java triggers qaction settingsAction. */
        if (!found && !close_after) silent_settings_until = GetTickCount() + 5000;
        int ok = 0, combo_idx = -1;
        if (dlg && tw_count && tw_top && ti_ccount && ti_child && ti_text && tw_edit_item
                && cb_find_text && cb_set_index
                && qt_find_children && qt_object_meta && qt_null_string && qt_from_utf8 && qt_utf16 && qt_string_dtor) {
            const void *any = qt_null_string;
            ListData *list = (ListData *)qt_list_null;
            qt_find_children(dlg, &any, qt_object_meta, &list, 1);
            void *tree = NULL;
            for (int k = list->begin; k < list->end; k++) {
                void *o = list->array[k];
                const void *(*gm)(const void *) = (const void *(*)(const void *))((*(void ***)o)[0]);
                const void *mo = gm(o);
                if (mo && !strcmp(cls_name(mo), "SettingsDialog::SettingsTreeWidget")) { tree = o; break; }
            }
            list_release(list);
            if (tree) {
                /* Iterative DFS over QTreeWidgetItems looking for text(0) == "Theme". */
                void *stack[512];
                int sp = 0;
                int top_n = tw_count(tree);
                for (int i = top_n - 1; i >= 0 && sp < 512; i--) stack[sp++] = tw_top(tree, i);
                while (sp > 0) {
                    void *it = stack[--sp];
                    if (!it) continue;
                    void *s0 = NULL;
                    ti_text(it, &s0, 0);
                    const wchar_t *u = qt_utf16(&s0);
                    int is_theme = u && !wcscmp(u, L"Theme");
                    qt_string_dtor(&s0);
                    if (is_theme) {
                        /* Open the delegate's QComboBox editor on column 1 and pick Light/Dark so Studio's
                           SettingsTreeWidget commits the change through ThemeManager immediately. */
                        tw_edit_item(tree, it, 1);
                        ListData *clist = (ListData *)qt_list_null;
                        qt_find_children(tree, &any, qt_object_meta, &clist, 1);
                        void *combo = NULL;
                        for (int k = clist->begin; k < clist->end; k++) {
                            void *o = clist->array[k];
                            void *(*cast)(void *, const char *) = (void *(*)(void *, const char *))((*(void ***)o)[1]);
                            if (cast(o, "QComboBox")) { combo = o; break; }
                        }
                        list_release(clist);
                        if (combo) {
                            void *qs = NULL;
                            qt_from_utf8(&qs, want, -1);
                            combo_idx = cb_find_text(combo, &qs, 0);
                            if (combo_idx >= 0) {
                                cb_set_index(combo, combo_idx);
                                if (cb_act_int) cb_act_int(combo, combo_idx);
                                if (cb_act_str) cb_act_str(combo, &qs);
                                /* Commit editor: clearFocus triggers QAbstractItemView::commitData + closeEditor. */
                                void (*w_clear_focus)(void *) = (void (*)(void *))(void *)GetProcAddress(widgets, "?clearFocus@QWidget@@QEAAXXZ");
                                if (w_clear_focus) w_clear_focus(combo);
                                ok = 1;
                            }
                            qt_string_dtor(&qs);
                        }
                        break;
                    }
                    int cc = ti_ccount(it);
                    for (int j = cc - 1; j >= 0 && sp < 512; j--) stack[sp++] = ti_child(it, j);
                }
            }
        }
        if (close_after && ok && dlg_hwnd && IsWindow(dlg_hwnd)) {
            PostMessageW(dlg_hwnd, WM_CLOSE, 0, 0);
            silent_settings_until = 0;
        }
        emit("{\"ok\":%s,\"found\":%s,\"idx\":%d,\"theme\":\"%s\"}\n", ok ? "true" : "false", found ? "true" : "false", combo_idx, want);
        }
    } else if (!strncmp(cmd, "hidefiledialog ", 15)) {
        int ms = atoi(cmd + 15);
        silent_filedialog_until = ms > 0 ? GetTickCount() + (DWORD)ms : 0;
        emit("{\"ok\":true}\n");
    } else {
        emit("{}\n");
    }
}

/* A request handed to the UI thread: the hook sees the posted message and runs it there. */
static char pending[512];
static HANDLE done_event;
/* Posted requests use a shared command and reply buffer. Only the matching message may
   claim the buffer. A message left behind by a timeout must never run the next action. */
static volatile LONG waiting_ticket;
static LONG next_ticket;
static int finishing_request;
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
    if (code == HC_ACTION && wp == PM_REMOVE && msg->message == WM_STUDIOMENU && msg->lParam == 0x5d1
            && msg->wParam && InterlockedCompareExchange(&waiting_ticket, 0, (LONG)msg->wParam) == (LONG)msg->wParam) {
        /* The requests that float or place panels themselves (a plugin's button pressed, "pluginpress", opens the
           plugin's panel the way Studio does). */
        in_run = !strncmp(pending, "tool ", 5) || !strncmp(pending, "float", 5) || !strncmp(pending, "docfloat ", 9)
            || !strncmp(pending, "dock", 4) || !strncmp(pending, "placescript ", 12) || !strncmp(pending, "showscript", 10)
            || !strncmp(pending, "showplace ", 10) || !strncmp(pending, "qd ", 3);
        run(pending);
        in_run = 0;
        SetEvent(done_event);
    }
    return CallNextHookEx(hook, code, wp, lp);
}

static BOOL CALLBACK check_popup(HWND hwnd, LPARAM found)
{
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != GetCurrentProcessId() || !IsWindowVisible(hwnd)) return TRUE;
    if (popup_candidate(hwnd)) { *(int *)found = 1; return FALSE; }
    return TRUE;
}

/* Whether one of Studio's windows other than the main one is a visible popup (a menu, Explorer's Insert Object
   list...). Walks top-level windows directly without GetWindowTextW (which sends a synchronous cross-thread
   WM_GETTEXT to Studio's UI thread for every window). */
static int popup_up(void)
{
    int found = 0;
    EnumWindows(check_popup, (LPARAM)&found);
    return found;
}

static int request(const char *cmd)
{
    if (finishing_request) {
        if (WaitForSingleObject(done_event, 0) != WAIT_OBJECT_0) return 0;
        finishing_request = 0;
    }
    if (!lvp_sync_done) lvp_sync_install();
    if (!strcmp(cmd, "lvpsync")) {
        outlen = 0;
        out[0] = 0;
        emit("{\"needed\":%s,\"hooked\":%s,\"spoof\":%s,\"spoof_hits\":%ld,\"codes\":%d,\"hits\":%ld}\n",
             lvp_sync_needed() ? "true" : "false", lvp_sync_hooked ? "true" : "false",
             lvp_spoof_gpu ? "true" : "false", (long)lvp_spoof_hits, lvp_sync_codes, (long)lvp_sync_hits);
        return 1;
    }
    if (!strcmp(cmd, "popupfitinfo")) {
        outlen = 0;
        out[0] = 0;
        emit("{\"area\":[%ld,%ld,%ld,%ld],\"seen\":%ld,\"stop\":%ld,\"moved\":%ld,\"hooks\":[%d,%d]}\n", fit_area[0],
             fit_area[1], fit_area[2], fit_area[3], fit_seen, fit_stop, fit_moved, window_pre_hook != NULL,
             window_hook != NULL);
        return 1;
    }
    if (!strncmp(cmd, "popupfit ", 9)) {
        /* popupfit X Y W H: the editor's part the app shows; the editor's popups kept in it (fit_popup). 0 0 0 0: none. */
        long a[4] = {0};
        int n = sscanf(cmd + 9, "%ld %ld %ld %ld", &a[0], &a[1], &a[2], &a[3]);
        if (n != 4 || a[2] <= 0 || a[3] <= 0) a[2] = a[3] = 0;
        fit_area[2] = 0;   /* (never half old, half new while the UI thread reads it) */
        fit_area[0] = a[0];
        fit_area[1] = a[1];
        fit_area[3] = a[3];
        fit_area[2] = a[2];
        outlen = 0;
        out[0] = 0;
        emit("{\"ok\":true}\n");
        return 1;
    }
    windows_fresh = 0;
    if (!main_window_kept()) find_windows();
    if (!main_window) return 0;
    int polled = !strcmp(cmd, "read") || !strcmp(cmd, "popups");
    if (polled && !popup_up()) {
        /* The app asks these over and over (menus, a panel's popups): with no popup window up at all the answer is
           known here, and Studio's UI thread is not woken for it. */
        outlen = 0;
        out[0] = 0;
        if (*cmd == 'r') {
            POINT c = {0};
            GetCursorPos(&c);
            emit("{\"menus\":[],\"cursor\":[%ld,%ld]}\n", c.x, c.y);
        } else {
            emit("{\"popups\":[],\"texttaps\":%d}\n", text_taps);
        }
        return 1;
    }
    DWORD ui = GetWindowThreadProcessId(main_window, NULL);
    if (ui != hooked_thread) {
        if (hook) UnhookWindowsHookEx(hook);
        hook = SetWindowsHookExW(WH_GETMESSAGE, on_message, NULL, ui);
        hooked_thread = hook ? ui : 0;
        if (!hook) return 0;
        if (window_hook) UnhookWindowsHookEx(window_hook);
        window_hook = SetWindowsHookExW(WH_CALLWNDPROCRET, on_window, NULL, ui);
        if (window_pre_hook) UnhookWindowsHookEx(window_pre_hook);
        window_pre_hook = SetWindowsHookExW(WH_CALLWNDPROC, on_window_pre, NULL, ui);
    }
    snprintf(pending, sizeof pending, "%s", cmd);
    ResetEvent(done_event);
    LONG ticket = next_ticket = next_ticket == LONG_MAX ? 1 : next_ticket + 1;
    InterlockedExchange(&waiting_ticket, ticket);
    if (PostMessageW(main_window, WM_STUDIOMENU, ticket, 0x5d1)
            && WaitForSingleObject(done_event, 3000) == WAIT_OBJECT_0) return 1;
    /* Cancel if still queued. If already running, leave its buffers alone until it finishes. */
    finishing_request = InterlockedCompareExchange(&waiting_ticket, 0, ticket) != ticket;
    return 0;
}

static int resolve(void)
{
    HMODULE core = GetModuleHandleW(L"Qt5Core.dll"), gui = GetModuleHandleW(L"Qt5Gui.dll"),
            widgets = GetModuleHandleW(L"Qt5Widgets.dll");
    if (!core || !gui || !widgets) return 0;
    qt_single_shot = (void (*)(int, const void *, const char *))(void *)GetProcAddress(core, "?singleShot@QTimer@@SAXHPEBVQObject@@PEBD@Z");
    qt_access_id = (unsigned (*)(void *))(void *)GetProcAddress(gui, "?uniqueId@QAccessible@@SAIPEAVQAccessibleInterface@@@Z");
    qt_access_by_id = (void *(*)(unsigned))(void *)GetProcAddress(gui, "?accessibleInterface@QAccessible@@SAPEAVQAccessibleInterface@@I@Z");
    qt_menu_active = (void (*)(void *, void *))(void *)GetProcAddress(widgets, "?setActiveAction@QMenu@@QEAAXPEAVQAction@@@Z");
    qt_find = (FindFn)(void *)GetProcAddress(widgets, "?find@QWidget@@SAPEAV1@_K@Z");
    qt_query = (QueryFn)(void *)GetProcAddress(gui, "?queryAccessibleInterface@QAccessible@@SAPEAVQAccessibleInterface@@PEAVQObject@@@Z");
    qt_utf16 = (Utf16Fn)(void *)GetProcAddress(core, "?utf16@QString@@QEBAPEBGXZ");
    qt_string_dtor = (StringDtorFn)(void *)GetProcAddress(core, "??1QString@@QEAA@XZ");
    qt_focus = (FocusFn)(void *)GetProcAddress(widgets, "?focusWidget@QApplication@@SAPEAVQWidget@@XZ");
    qt_set_app_state = (AppStateFn)(void *)GetProcAddress(gui, "?setApplicationState@QGuiApplicationPrivate@@SAXW4ApplicationState@Qt@@_N@Z");
    qt_parent = (ParentFn)(void *)GetProcAddress(widgets, "?parentWidget@QWidget@@QEBAPEAV1@XZ");
    qt_plain_zoom = (SetIntFn)(void *)GetProcAddress(widgets, "?zoomIn@QPlainTextEdit@@QEAAXH@Z");
    qt_text_zoom = (SetIntFn)(void *)GetProcAddress(widgets, "?zoomIn@QTextEdit@@QEAAXH@Z");
    qt_cursor_rect = (int *(*)(const void *, int *))(void *)GetProcAddress(widgets, "?cursorRect@QPlainTextEdit@@QEBA?AVQRect@@XZ");
    qt_viewport = (void *(*)(const void *))(void *)GetProcAddress(widgets, "?viewport@QAbstractScrollArea@@QEBAPEAVQWidget@@XZ");
    qt_map_to_global = (int *(*)(const void *, int *, const int *))(void *)GetProcAddress(widgets,
        "?mapToGlobal@QWidget@@QEBA?AVQPoint@@AEBV2@@Z");
    qt_hscrollbar = (void *(*)(const void *))(void *)GetProcAddress(widgets,
        "?horizontalScrollBar@QAbstractScrollArea@@QEBAPEAVQScrollBar@@XZ");
    qt_vscrollbar = (void *(*)(const void *))(void *)GetProcAddress(widgets,
        "?verticalScrollBar@QAbstractScrollArea@@QEBAPEAVQScrollBar@@XZ");
    qt_slider_value = (int (*)(const void *))(void *)GetProcAddress(widgets, "?value@QAbstractSlider@@QEBAHXZ");
    qt_slider_min = (int (*)(const void *))(void *)GetProcAddress(widgets, "?minimum@QAbstractSlider@@QEBAHXZ");
    qt_slider_max = (int (*)(const void *))(void *)GetProcAddress(widgets, "?maximum@QAbstractSlider@@QEBAHXZ");
    qt_slider_set = (void (*)(void *, int))(void *)GetProcAddress(widgets, "?setValue@QAbstractSlider@@QEAAXH@Z");
    qt_set_vscroll_mode = (void (*)(void *, int))(void *)GetProcAddress(widgets,
        "?setVerticalScrollMode@QAbstractItemView@@QEAAXW4ScrollMode@1@@Z");
    qt_action_icon = (ActionIconFn)(void *)GetProcAddress(widgets, "?icon@QAction@@QEBA?AVQIcon@@XZ");
    qt_widget_actions = (ActionsFn)(void *)GetProcAddress(widgets, "?actions@QWidget@@QEBA?AV?$QList@PEAVQAction@@@@XZ");
    qt_action_text = (ActionTextFn)(void *)GetProcAddress(widgets, "?text@QAction@@QEBA?AVQString@@XZ");
    qt_action_separator = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isSeparator@QAction@@QEBA_NXZ");
    qt_action_enabled = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isEnabled@QAction@@QEBA_NXZ");
    qt_action_checkable = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isCheckable@QAction@@QEBA_NXZ");
    qt_action_checked = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isChecked@QAction@@QEBA_NXZ");
    qt_action_visible = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isVisible@QAction@@QEBA_NXZ");
    qt_action_menu = (ActionMenuFn)(void *)GetProcAddress(widgets, "?menu@QAction@@QEBAPEAVQMenu@@XZ");
    qt_menu_action_geom = (MenuActionGeomFn)(void *)GetProcAddress(widgets, "?actionGeometry@QMenu@@QEBA?AVQRect@@PEAVQAction@@@Z");
    qt_action_shortcut = (ActionShortcutFn)(void *)GetProcAddress(widgets, "?shortcut@QAction@@QEBA?AVQKeySequence@@XZ");
    qt_keyseq_tostring = (KeySeqToStringFn)(void *)GetProcAddress(gui, "?toString@QKeySequence@@QEBA?AVQString@@W4SequenceFormat@1@@Z");
    qt_keyseq_dtor = (DtorFn)(void *)GetProcAddress(gui, "??1QKeySequence@@QEAA@XZ");
    qt_widget_action_default = (ActionMenuFn)(void *)GetProcAddress(widgets, "?defaultWidget@QWidgetAction@@QEBAPEAVQWidget@@XZ");
    qt_widget_action_created = (ActionsFn)(void *)GetProcAddress(widgets,
        "?createdWidgets@QWidgetAction@@IEBA?AV?$QList@PEAVQWidget@@@@XZ");
    qt_button_text = (ActionTextFn)(void *)GetProcAddress(widgets, "?text@QAbstractButton@@QEBA?AVQString@@XZ");
    qt_button_checkable = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isCheckable@QAbstractButton@@QEBA_NXZ");
    qt_button_checked = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isChecked@QAbstractButton@@QEBA_NXZ");
    qt_label_text = (ActionTextFn)(void *)GetProcAddress(widgets, "?text@QLabel@@QEBA?AVQString@@XZ");
    qt_widget_enabled = (ActionBoolFn)(void *)GetProcAddress(widgets, "?isEnabled@QWidget@@QEBA_NXZ");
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
        qtn_widget_of = (PanelWidgetFn)(void *)GetProcAddress(docking, "?widget@DockWidgetPanel@Qtitan@@QEBAPEAVQWidget@@XZ");
        qtn_caption = (PanelCaptionFn)(void *)GetProcAddress(docking, "?caption@DockWidgetPanel@Qtitan@@QEBAAEBVQString@@XZ");
        qtn_active = (PanelActiveFn)(void *)GetProcAddress(docking, "?isActive@DockWidgetPanel@Qtitan@@QEBA_NXZ");
        qtn_manager = (PanelManagerFn)(void *)GetProcAddress(docking, "?dockManager@DockPanelBase@Qtitan@@QEBAPEAVDockPanelManager@2@XZ");
        qtn_add_window = (AddDockWindowFn)(void *)GetProcAddress(docking,
            "?addDockWindow@DockPanelManager@Qtitan@@QEAAPEAVDockWindow@2@PEAVDockPanelBase@2@AEBVQRect@@@Z");
        qtn_insert_panel = (void (*)(void *, void *, int, void *))(void *)GetProcAddress(docking,
            "?insertDockPanel@DockPanelManager@Qtitan@@QEAAXPEAVDockWidgetPanel@2@W4DockPanelArea@2@PEAVDockPanelBase@2@@Z");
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
    qt_set_max_height = (SetIntFn)(void *)GetProcAddress(widgets, "?setMaximumHeight@QWidget@@QEAAXH@Z");
    qt_min_w = (int (*)(const void *))(void *)GetProcAddress(widgets, "?minimumWidth@QWidget@@QEBAHXZ");
    qt_min_h = (int (*)(const void *))(void *)GetProcAddress(widgets, "?minimumHeight@QWidget@@QEBAHXZ");
    qt_max_w = (int (*)(const void *))(void *)GetProcAddress(widgets, "?maximumWidth@QWidget@@QEBAHXZ");
    qt_max_h = (int (*)(const void *))(void *)GetProcAddress(widgets, "?maximumHeight@QWidget@@QEBAHXZ");
    qt_splitter_orient = (SetIntFn)(void *)GetProcAddress(widgets, "?setOrientation@QSplitter@@QEAAXW4Orientation@Qt@@@Z");
    qt_table_vheader = (void *(*)(const void *))(void *)GetProcAddress(widgets, "?verticalHeader@QTableView@@QEBAPEAVQHeaderView@@XZ");
    qt_table_rows = (int (*)(const void *))(void *)GetProcAddress(widgets, "?rowCount@QTableWidget@@QEBAHXZ");
    qt_default_section = (SetIntFn)(void *)GetProcAddress(widgets, "?setDefaultSectionSize@QHeaderView@@QEAAXH@Z");
    qt_tree_header = (void *(*)(const void *))(void *)GetProcAddress(widgets, "?header@QTreeView@@QEBAPEAVQHeaderView@@XZ");
    qt_section_mode = (void (*)(void *, int, int))(void *)GetProcAddress(widgets,
            "?setSectionResizeMode@QHeaderView@@QEAAXHW4ResizeMode@1@@Z");
    qt_set_column_width = (void (*)(void *, int, int))(void *)GetProcAddress(widgets, "?setColumnWidth@QTreeView@@QEAAXHH@Z");
    qt_set_modality = (SetIntFn)(void *)GetProcAddress(widgets, "?setWindowModality@QWidget@@QEAAXW4WindowModality@Qt@@@Z");
    qt_window_handle = (void *(*)(const void *))(void *)GetProcAddress(widgets, "?windowHandle@QWidget@@QEBAPEAVQWindow@@XZ");
    qt_hide_modal = (void (*)(void *))(void *)GetProcAddress(gui, "?hideModalWindow@QGuiApplicationPrivate@@SAXPEAVQWindow@@@Z");
    qt_widget_layout = (void *(*)(const void *))(void *)GetProcAddress(widgets, "?layout@QWidget@@QEBAPEAVQLayout@@XZ");
    qt_add_strut = (void (*)(void *, int))(void *)GetProcAddress(widgets, "?addStrut@QBoxLayout@@QEAAXH@Z");
    qt_layout_activate = (char (*)(void *))(void *)GetProcAddress(widgets, "?activate@QLayout@@QEAA_NXZ");
    qt_button_meta = (const void *)GetProcAddress(widgets, "?staticMetaObject@QAbstractButton@@2UQMetaObject@@B");
    qt_widget_meta = (const void *)GetProcAddress(widgets, "?staticMetaObject@QWidget@@2UQMetaObject@@B");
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
    qt_set_style_sheet = (void (*)(void *, const void *))(void *)GetProcAddress(widgets, "?setStyleSheet@QWidget@@QEAAXAEBVQString@@@Z");
    qt_style_sheet = (void *(*)(const void *, void *))(void *)GetProcAddress(widgets, "?styleSheet@QWidget@@QEBA?AVQString@@XZ");
    qt_adjust_size = (WidgetVoidFn)(void *)GetProcAddress(widgets, "?adjustSize@QWidget@@QEAAXXZ");
    qt_widget_resize = (void (*)(void *, const int *))(void *)GetProcAddress(widgets, "?resize@QWidget@@QEAAXAEBVQSize@@@Z");
    qt_find_children = (FindChildrenFn)(void *)GetProcAddress(core,
        "?qt_qFindChildren_helper@@YAXPEBVQObject@@AEBVQString@@AEBUQMetaObject@@PEAV?$QList@PEAX@@V?$QFlags@W4FindChildOption@Qt@@@@@Z");
    qt_list_null = (const void *)GetProcAddress(core, "?shared_null@QListData@@2UData@1@B");
    qt_list_dispose = (void (*)(void *))(void *)GetProcAddress(core, "?dispose@QListData@@SAXPEAUData@1@@Z");
    qt_object_meta = (const void *)GetProcAddress(core, "?staticMetaObject@QObject@@2UQMetaObject@@B");
    qt_object_name = (void *(*)(const void *, void *))(void *)GetProcAddress(core, "?objectName@QObject@@QEBA?AVQString@@XZ");
    qt_null_string = (const void *)GetProcAddress(core, "?shared_null@QArrayData@@2QBU1@B");
    qt_class_name = (ClassNameFn)(void *)GetProcAddress(core, "?className@QMetaObject@@QEBAPEBDXZ");
    im_focus_object = (FocusObjectFn)(void *)GetProcAddress(gui, "?focusObject@QGuiApplication@@SAPEAVQObject@@XZ");
    im_query_ctor = (QueryCtorFn)(void *)GetProcAddress(gui,
        "??0QInputMethodQueryEvent@@QEAA@V?$QFlags@W4InputMethodQuery@Qt@@@@@Z");
    im_query_value = (QueryValueFn)(void *)GetProcAddress(gui,
        "?value@QInputMethodQueryEvent@@QEBA?AVQVariant@@W4InputMethodQuery@Qt@@@Z");
    im_query_dtor = (QueryDtorFn)(void *)GetProcAddress(gui, "??1QInputMethodQueryEvent@@UEAA@XZ");
    im_send_event = (SendEventFn)(void *)GetProcAddress(core, "?sendEvent@QCoreApplication@@SA_NPEAVQObject@@PEAVQEvent@@@Z");
    qt_mouse_ctor = (MouseEventCtorFn)(void *)GetProcAddress(gui,
        "??0QMouseEvent@@QEAA@W4Type@QEvent@@AEBVQPointF@@11W4MouseButton@Qt@@V?$QFlags@W4MouseButton@Qt@@@@V?$QFlags@W4KeyboardModifier@Qt@@@@@Z");
    qt_mouse_dtor = (MouseEventDtorFn)(void *)GetProcAddress(gui, "??1QMouseEvent@@UEAA@XZ");
    im_variant_bool = (VariantBoolFn)(void *)GetProcAddress(core, "?toBool@QVariant@@QEBA_NXZ");
    im_variant_dtor = (VariantDtorFn)(void *)GetProcAddress(core, "??1QVariant@@QEAA@XZ");
    qt_weak_ref = (WeakRef *(*)(const void *))(void *)GetProcAddress(core,
        "?getAndRef@ExternalRefCountData@QtSharedPointer@@SAPEAU12@PEBVQObject@@@Z");
    if (qt_class_name) hook_widget_move();
    hook_connected_state();
    return qt_find && qt_query && qt_utf16 && qt_string_dtor && qt_focus && qt_parent;
}

static DWORD WINAPI serve(LPVOID unused)
{
    WSADATA wsa;
    lvp_sync_install();
    done_event = CreateEventW(NULL, TRUE, FALSE, NULL);
    if (WSAStartup(MAKEWORD(2, 2), &wsa) || !done_event) return 1;
    int resolved = 0;
    for (int i = 0; i < 120 && !(resolved = resolve()); i++) Sleep(500);
    if (!resolved) return 1;
    lvp_sync_install();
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
        /* Read in blocks up to the newline (one request per connection: anything after it is dropped). A byte per
           recv was a Wine socket call per byte. */
        char line[512] = {0};
        int got = 0;
        char *end = NULL;
        while (got < (int)sizeof line - 1 && !end) {
            int n = recv(c, line + got, (int)sizeof line - 1 - got, 0);
            if (n <= 0) break;
            end = memchr(line + got, '\n', (size_t)n);
            got += n;
        }
        if (end) got = (int)(end - line);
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
