FROM python:3.12-slim-bookworm
ENV PYTHONUNBUFFERED=1 YOLO_CONFIG_DIR=/tmp/ultralytics OMP_NUM_THREADS=2 MKL_NUM_THREADS=2
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg libgl1 libglib2.0-0 ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 1820 vision && useradd -u 1820 -g vision -M vision \
    && install -d -o vision -g vision /data
RUN pip install --no-cache-dir --extra-index-url https://download.pytorch.org/whl/cpu \
    torch==2.6.0+cpu torchvision==0.21.0+cpu ultralytics==8.3.200
WORKDIR /app
COPY fixtures.py model.yaml train.py vision.py search_ops.py face_route.py task_fixture.py person_frame.py onvif_lab_person.py LICENSE ./
COPY face_assets ./face_assets
ARG ENABLE_FACE_ROUTE=false
RUN if [ "$ENABLE_FACE_ROUTE" = "true" ]; then sh face_assets/download.sh; fi
RUN --network=none python train.py
USER vision
CMD ["python", "search_ops.py"]
