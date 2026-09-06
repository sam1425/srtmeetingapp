#include <obs-frontend-api.h>
#include <obs-module.h>
#include <plugin-support.h>

#include "plugin-dock.h"
#include "scene-manager.h"
#include "srt-broker.h"

OBS_DECLARE_MODULE()
OBS_MODULE_USE_DEFAULT_LOCALE(PLUGIN_NAME, "en-US")

static constexpr int BROKER_PORT = 9000;

static void on_frontend_event(enum obs_frontend_event event, void *)
{
	if (event == OBS_FRONTEND_EVENT_FINISHED_LOADING)
		setup_plugin_dock(BROKER_PORT);
}

bool obs_module_load(void)
{
	obs_log(LOG_INFO, "SRT Meeting plugin v%s loaded", PLUGIN_VERSION);

	obs_frontend_add_event_callback(on_frontend_event, nullptr);

	if (!s_broker.start(BROKER_PORT)) {
		obs_log(LOG_ERROR, "Broker failed to start");
		return false;
	}

	return true;
}

void obs_module_unload(void)
{
	obs_frontend_remove_event_callback(on_frontend_event, nullptr);

	s_broker.stop();
	s_scene_manager.shutdown();

	if (s_dock_widget) {
		obs_frontend_remove_dock("srtMeetingControlDock");
		/* BRK-7: do NOT call delete directly — the widget was parented to
		 *        main_window, so Qt will also delete it on parent destroy.
		 *        Use deleteLater() and clear our pointer so we never touch it. */
		s_dock_widget->setParent(nullptr);
		s_dock_widget->deleteLater();
		s_dock_widget = nullptr;
	}
	s_participants_list = nullptr;

	obs_log(LOG_INFO, "SRT Meeting plugin unloaded");
}
