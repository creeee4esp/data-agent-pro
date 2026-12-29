/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

<template>
	<div class="welcome">
		<svg
			viewBox="0 0 1440 328"
			preserveAspectRatio="none"
			class="ribbons"
			aria-hidden="true"
		>
			<defs>
				<linearGradient id="sky-wave">
					<stop stop-color="#5e9bff" />
					<stop offset=".23" stop-color="#7289ff" />
					<stop offset=".46" stop-color="#779aff" stop-opacity="0" />
					<stop offset=".54" stop-color="#7387ff" stop-opacity="0" />
					<stop offset=".78" stop-color="#9183ff" />
					<stop offset="1" stop-color="#5779fb" />
				</linearGradient>
			</defs>
			<g fill="none" stroke="url(#sky-wave)">
				<path
					v-for="i in 42"
					:key="i"
					:d="
						'M-10 ' +
						(110 + i * 3.5) +
						' C 190 ' +
						(322 - i * 5.8) +
						' 240 ' +
						(19 + i * 5.8) +
						' 487 ' +
						(161 + i * 1.8) +
						' S 784 238 973 ' +
						(151 + i * 2) +
						' S 1250 ' +
						(320 - i * 7) +
						' 1450 ' +
						(76 + i * 4.2)
					"
					:stroke-opacity="0.4 - i * 0.005"
					stroke-width=".95"
				/>
				<path
					v-for="i in 24"
					:key="'dot' + i"
					:d="
						'M-10 ' +
						(80 + i * 6) +
						' Q200 ' +
						(20 + i * 6) +
						' 406 ' +
						(172 + i * 3) +
						' T 909 149 Q1260 ' +
						(5 + i * 5) +
						' 1450 ' +
						(130 + i * 5)
					"
					stroke-dasharray="1 7"
					stroke-width="1.4"
					stroke-opacity=".24"
				/>
			</g>
		</svg>
		<svg class="crystal" viewBox="0 0 150 116" aria-hidden="true">
			<defs>
				<linearGradient id="base" x1="0" y1="1" x2=".95" y2="0">
					<stop stop-color="#3c92ff" />
					<stop offset=".5" stop-color="#3644ec" />
					<stop offset="1" stop-color="#8469ff" />
				</linearGradient>
				<linearGradient id="ice" x2=".9" y2=".4">
					<stop stop-color="#9ef1ff" />
					<stop offset=".45" stop-color="#589fff" />
					<stop offset="1" stop-color="#8277ff" />
				</linearGradient>
				<linearGradient id="edge">
					<stop stop-color="#689aff" />
					<stop offset=".48" stop-color="#bfdfff" />
					<stop offset=".54" stop-color="#8182ff" />
					<stop offset="1" stop-color="#4b42ca" />
				</linearGradient>
				<path
					id="layer"
					d="M29 37 Q21 32 29 27 L67 7 Q75 3 83 7 L121 27 Q129 32 121 37 L83 57 Q75 61 67 57Z"
				/>
			</defs>
			<g
				v-for="n in [2, 1, 0]"
				:key="n"
				:transform="'translate(0,' + n * 19 + ')'"
			>
				<use href="#layer" y="6" fill="url(#edge)" />
				<use
					href="#layer"
					:fill="n === 0 ? 'url(#ice)' : 'url(#base)'"
					stroke="#d2e4ff"
					stroke-width="1.5"
				/>
			</g>
			<path
				d="M56 34L68 28L78 33L95 24M87 23L96 24L95 29"
				fill="none"
				stroke="white"
				stroke-width="4"
				stroke-linejoin="round"
				stroke-linecap="round"
			/>
			<path
				d="M124 3Q125 13 135 14Q125 15 124 25Q123 15 113 14Q123 13 124 3M20 55Q21 61 27 62Q21 63 20 69Q19 63 13 62Q19 61 20 55"
				fill="#788eff"
			/>
		</svg>
		<h1>今天想分析什么<span>？</span></h1>
		<p>用自然语言提问，获取数据、图表和分析报告</p>
	</div>
</template>

<style scoped>
.welcome {
	text-align: center;
	position: relative;
	isolation: isolate;
	margin-bottom: 30px;
}
.ribbons {
	position: absolute;
	width: 100cqw;
	height: 310px;
	left: 50%;
	transform: translateX(-50%);
	bottom: -56px;
	z-index: -1;
	pointer-events: none;
}
.crystal {
	display: block;
	width: 126px;
	margin: 0 auto 11px;
	filter: drop-shadow(0 12px 12px #4b5de632);
}
h1 {
	font-size: clamp(30px, 2.7vw, 40px);
	letter-spacing: 0.5px;
	line-height: 1.4;
	color: #172344;
	font-weight: 650;
	padding-left: 0.6em;
}
h1 span {
	color: #4b62f4;
}
p {
	margin-top: 9px;
	font-size: 15px;
	color: #657596;
	letter-spacing: 0.4px;
}
@media (max-height: 780px) {
	.crystal {
		width: 102px;
	}
	.welcome {
		margin-bottom: 23px;
	}
}
@media (max-width: 700px) {
	.crystal {
		width: 92px;
	}
	p {
		font-size: 13px;
		letter-spacing: 0;
	}
	.ribbons {
		height: 195px;
		bottom: 15px;
		opacity: 0.65;
	}
	.welcome {
		margin-bottom: 22px;
	}
	h1 {
		font-size: 28px;
	}
}
</style>
