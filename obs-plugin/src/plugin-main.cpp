#include <obs-module.h>

OBS_DECLARE_MODULE()
OBS_MODULE_USE_DEFAULT_LOCALE("lensbridge", "en-US")

MODULE_EXPORT const char *obs_module_description(void)
{
	return "LensBridge: Android phone camera over USB (ADB) with OIS/EIS stabilization";
}

void lensbridge_register_source();

bool obs_module_load(void)
{
	lensbridge_register_source();
	blog(LOG_INFO, "[LensBridge] plugin loaded (version %s)", LENSBRIDGE_VERSION);
	return true;
}
