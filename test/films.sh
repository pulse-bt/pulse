#!/bin/bash
# Two short films of different shape for the tests
mkdir -p "$1"
ffmpeg -loglevel error -y -f lavfi -i gradients=s=1920x1080:r=30:d=3:c0=0x5865b8:c1=0xf2a65a:c2=0xe66d8b:n=3:speed=0.02 -f lavfi -i sine=440:d=3 -c:v libx264 -pix_fmt yuv420p -c:a aac "$1/wide.mp4"
ffmpeg -loglevel error -y -f lavfi -i gradients=s=480x640:r=30:d=3:c0=0x7b5bb8:c1=0x6fb7a8:n=2:speed=0.02 -f lavfi -i sine=660:d=3 -c:v libx264 -pix_fmt yuv420p -c:a aac "$1/tall.mp4"
