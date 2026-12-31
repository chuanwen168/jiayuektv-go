# Go 版 KTV 服务端镜像（多阶段构建）
#
# 运行阶段依赖 ffmpeg 与 VAAPI 用户态驱动库：
#   - libva2/libva-drm2  ：VAAPI 运行时库
#   - va-driver-all      ：自动装好 Intel(iHD/i965)、AMD/Mesa(radeonsi) 等常见
#                          核显/独显的 VAAPI 驱动实现
#   - vainfo             ：诊断工具，确认容器内能否看到并枚举硬件能力
# 没有这些库时 h264_vaapi 初始化会失败，但代码里已处理"VAAPI 不可用"情形，
# 会自动回退到 libx264 软件编码，不会导致转码彻底失败。

# ---------- 构建阶段 ----------
FROM golang:1.27-bookworm AS builder

WORKDIR /build

# 先复制依赖清单以利用构建缓存。
COPY go.mod go.sum ./
RUN go env -w GOFLAGS=-mod=mod GOPROXY=https://goproxy.cn,direct GOSUMDB=off && \
    go mod download

# 复制源码并静态编译（modernc.org/sqlite 为纯 Go 实现，无需 CGO）。
# GOOS/GOARCH/GOARM 由 buildx 按目标平台注入（amd64 / arm64 / arm/v7），
# 这样同一份 Dockerfile 可在 linux/amd64,linux/arm64,linux/arm/v7 三平台复用。
ARG TARGETOS
ARG TARGETARCH
ARG TARGETVARIANT
COPY . .
RUN CGO_ENABLED=0 GOOS=${TARGETOS:-linux} GOARCH=${TARGETARCH:-amd64} GOARM=${TARGETVARIANT#v} \
    go build -trimpath -ldflags="-s -w" -o ktv-server .

# ---------- 运行阶段 ----------
FROM debian:bookworm-slim

# 国内网络无法直连 deb.debian.org（apt update 超时），换成清华镜像源
# （实测阿里云源在这台机器上只有几十 KB/s，清华源能跑到 8 MB/s）。
# debian:bookworm 的 apt 源在 deb822 格式的 debian.sources 中，替换域名即可。
RUN sed -i 's|deb.debian.org|mirrors.tuna.tsinghua.edu.cn|g' /etc/apt/sources.list.d/debian.sources

# 是否安装 VAAPI 硬件转码驱动栈。x86 主机（Intel/AMD 核显）需要；
# ARM 电视盒子/开发板没有 VAAPI，va-driver-all 只会带来 ~140MB 的 Mesa/LLVM 驱动，可置 0 精简。
ARG WITH_VAAPI=1
RUN apt-get update && apt-get install -y --no-install-recommends \
      ffmpeg \
      libva2 libva-drm2 \
      $([ "$WITH_VAAPI" = "1" ] && echo "va-driver-all vainfo") \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY --from=builder /build/ktv-server .
COPY web ./web

ENV DATA_DIR=/data
ENV MV_DIR=/mv
ENV MV_NET_DIR=/mv-net
ENV SINGER_DIR=/singer
ENV PORT=8080

EXPOSE 8080
# /data 数据库/封面 · /mv 本地曲库 · /mv-net 网盘曲库 · /singer 歌手头像
VOLUME ["/data", "/mv", "/mv-net", "/singer"]

CMD ["./ktv-server"]
