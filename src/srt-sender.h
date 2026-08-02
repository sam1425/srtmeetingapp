#pragma once

#include <string>
#include <atomic>
#include <obs.h>

class SRTSender {
public:
	SRTSender();
	~SRTSender();

	bool start();
	void stop();
	bool is_active() const;

private:
	std::atomic<bool> active_{false};
	obs_output_t *output_{nullptr};
};

extern SRTSender s_sender;
