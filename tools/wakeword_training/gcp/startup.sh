#!/bin/bash
set -euo pipefail
# Rendered locally. GCE enforces an independent maximum runtime.
shutdown -P +@STOP@
bucket=gs://@BUCKET@
SECONDS=0
mode=@MODE@
dir=/var/lib/wwjob
mkdir -p "$dir/work/full" "$dir/src"
cd "$dir"
exec >>job.log 2>&1

storage() {
    docker run --rm -v "$dir:/data" -w /data gcr.io/google.com/cloudsdktool/google-cloud-cli:slim \
        gcloud storage "$@"
}

finish() {
    status=$?
    trap - EXIT INT TERM
    set +e
    docker stop -t 20 ww-training
    echo "$status" > status
    mkdir -p work/full
    cp job.log work/full/
    cp status work/full/
    (cd work/full && sha256sum -- * > ../SHA256SUMS && mv ../SHA256SUMS .)
    tar -czf results.tgz -C work/full .
    for attempt in 1 2 3; do
        storage cp results.tgz "$bucket/results.tgz" && break
        sleep 10
    done
    poweroff
}
trap finish EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
systemctl start gcr-online.target docker.socket docker
# COS mounts /var noexec. Allow loading the freshly built runner only under work.
mount --bind "$dir/work" "$dir/work"
mount -o remount,bind,exec "$dir/work"
storage cp "$bucket/input.tgz" input.tgz
echo "@SHA@  input.tgz" | sha256sum -c -
tar -xzf input.tgz -C src
options=()
device=cpu
if [[ "$mode" == gpu ]]; then
    cos-extensions install gpu
    mount --bind /var/lib/nvidia /var/lib/nvidia
    mount -o remount,exec /var/lib/nvidia
    /var/lib/nvidia/bin/nvidia-smi
    options=(--device /dev/nvidia0 --device /dev/nvidia-uvm --device /dev/nvidiactl
        -v /var/lib/nvidia/lib64:/usr/local/nvidia/lib64:ro -e LD_LIBRARY_PATH=/usr/local/nvidia/lib64)
    device=cuda
fi
docker build --build-arg "MODE=$mode" -t ww-training src
rmdir work/full
remaining=$((@TIMEOUT@ * 60 - SECONDS))
((remaining > 0)) || exit 124
timeout --kill-after=30s "$remaining" docker run --name ww-training \
    "${options[@]}" -v "$dir/work:/work" ww-training --device "$device"
