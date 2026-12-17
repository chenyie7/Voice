#!/usr/bin/env node
import { cpSync, existsSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { cpus } from "node:os";
import { join } from "node:path";
import { fail, repoRoot, run } from "./lib/cli.ts";

const FFMPEG_TAG = "n6.0.1";
const API_LEVEL = "28";
const DECODERS = ["wmav1", "wmav2", "wmapro"];
const ABIS = [
  {
    abi: "arm64-v8a",
    arch: "aarch64",
    cpu: "armv8-a",
    triple: "aarch64-linux-android",
    cflags: "",
    ldflags: "",
  },
  {
    abi: "armeabi-v7a",
    arch: "arm",
    cpu: "armv7-a",
    triple: "armv7a-linux-androideabi",
    cflags: "-march=armv7-a -mfloat-abi=softfp",
    ldflags: "-Wl,--fix-cortex-a8",
  },
];

const ndk = process.env.ANDROID_NDK_HOME;
if (!ndk || !existsSync(ndk)) fail("Set ANDROID_NDK_HOME to the Android NDK directory.");
const host = process.platform === "darwin" ? "darwin-x86_64" : "linux-x86_64";
const toolchain = join(ndk, "toolchains/llvm/prebuilt", host, "bin");
if (!existsSync(toolchain)) fail(`No toolchain at ${toolchain}`);

const root = repoRoot();
const srcDir = join(root, "build/ffmpeg-src");
const outRoot = join(root, "core/ffmpeg/src/main/jni/ffmpeg/android-libs");

if (!existsSync(srcDir)) {
  run(
    "git",
    ["clone", "--depth", "1", "--branch", FFMPEG_TAG, "https://github.com/FFmpeg/FFmpeg.git", srcDir],
    { inherit: true, check: true },
  );
}

for (const { abi, arch, cpu, triple, cflags, ldflags } of ABIS) {
  const buildDir = join(root, "build/ffmpeg-build", abi);
  rmSync(buildDir, { recursive: true, force: true });
  mkdirSync(buildDir, { recursive: true });
  rmSync(join(outRoot, abi), { recursive: true, force: true });
  const args = [
    `--prefix=${join(outRoot, abi)}`,
    `--arch=${arch}`,
    `--cpu=${cpu}`,
    "--target-os=android",
    `--cross-prefix=${join(toolchain, `${triple}${API_LEVEL}-`)}`,
    `--nm=${join(toolchain, "llvm-nm")}`,
    `--ar=${join(toolchain, "llvm-ar")}`,
    `--ranlib=${join(toolchain, "llvm-ranlib")}`,
    `--strip=${join(toolchain, "llvm-strip")}`,
    "--enable-static",
    "--disable-shared",
    "--enable-pic",
    "--disable-doc",
    "--disable-programs",
    "--disable-everything",
    "--disable-avdevice",
    "--disable-avformat",
    "--disable-swscale",
    "--disable-postproc",
    "--disable-avfilter",
    "--disable-symver",
    "--disable-network",
    "--disable-debug",
    "--disable-v4l2-m2m",
    "--disable-vulkan",
    "--enable-swresample",
    `--extra-ldflags=-Wl,-z,max-page-size=16384 ${ldflags}`.trim(),
    ...(cflags ? [`--extra-cflags=${cflags}`] : []),
    ...DECODERS.map((decoder) => `--enable-decoder=${decoder}`),
  ];
  run(join(srcDir, "configure"), args, { cwd: buildDir, inherit: true, check: true });
  run("make", [`-j${cpus().length}`], { cwd: buildDir, inherit: true, check: true });
  run("make", ["install"], { cwd: buildDir, inherit: true, check: true });
  rmSync(join(outRoot, abi, "share"), { recursive: true, force: true });
  rmSync(join(outRoot, abi, "lib", "pkgconfig"), { recursive: true, force: true });
  console.log(`Built ${abi}`);
}

cpSync(join(srcDir, "COPYING.LGPLv2.1"), join(outRoot, "COPYING.LGPLv2.1"));
writeFileSync(join(outRoot, "VERSION"), `${FFMPEG_TAG}\n`);
console.log(`FFmpeg ${FFMPEG_TAG} written to ${outRoot}`);
