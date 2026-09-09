#include "srt-sender.h"
#include <obs-module.h>
#include <plugin-support.h>

SRTSender s_sender;

SRTSender::SRTSender() {}

SRTSender::~SRTSender()
{
	stop();
}

bool SRTSender::start()
{
	if (active_)
		return true;

	std::string url = "srt://iduai.duckdns.org:9000";

	// Use OBS's built-in "Custom Output (FFmpeg)" which handles both encoding and muxing
	obs_data_t *settings = obs_data_create();
	obs_data_set_string(settings, "url", url.c_str());
	obs_data_set_string(settings, "format_name", "mpegts");
	obs_data_set_string(settings, "video_encoder", "libx264");
	obs_data_set_int(settings, "video_bitrate", 2500);
	obs_data_set_string(settings, "audio_encoder", "aac");
	obs_data_set_int(settings, "audio_bitrate", 128);

	output_ = obs_output_create("ffmpeg_output", "srt_sender_output", settings, nullptr);
	obs_data_release(settings);

	if (!output_) {
		obs_log(LOG_ERROR, "Failed to create ffmpeg_output for SRT sender");
		return false;
	}

	if (!obs_output_start(output_)) {
		obs_log(LOG_ERROR, "Failed to start SRT sender output to %s", url.c_str());
		obs_output_release(output_);
		output_ = nullptr;
		return false;
	}

	active_ = true;
	obs_log(LOG_INFO, "SRT sender started broadcasting to %s", url.c_str());
	return true;
}

void SRTSender::stop()
{
	if (!active_)
		return;

	if (output_) {
		obs_output_stop(output_);
		obs_output_release(output_);
		output_ = nullptr;
	}

	active_ = false;
	obs_log(LOG_INFO, "SRT sender stopped");
}

bool SRTSender::is_active() const
{
	return active_.load();
}
