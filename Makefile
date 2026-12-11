SDK ?= $(ANDROID_HOME)
SDK := $(if $(strip $(SDK)),$(SDK),$(ANDROID_SDK_ROOT))
PYTHON ?= python3

.PHONY: assets build clean

assets:
	@test -n "$(CANOE_PAYLOAD)" -a -n "$(HAWI_PAYLOAD)" -a -n "$(CANOE_REVISION)" -a -n "$(HAWI_REVISION)"
	$(PYTHON) pack_payloads.py combine --canoe "$(CANOE_PAYLOAD)" --hawi "$(HAWI_PAYLOAD)" --canoe-revision "$(CANOE_REVISION)" --hawi-revision "$(HAWI_REVISION)" --manager-revision "$(shell git rev-parse HEAD)" --assets app/build/generated/payloadAssets

build: assets
	ANDROID_HOME="$(SDK)" ./gradlew assembleRelease

clean:
	rm -rf build app/build .gradle
