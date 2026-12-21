/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.dataagent.util;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class FluxUtilTest {

	/** 代表"节点 span"的假 span：只要 SpanContext 有效即可，不需要 SDK。 */
	private static final Span NODE_SPAN = Span.wrap(SpanContext.create("0af7651916cd43dd8448eb211c80319c",
			"b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault()));

	@Test
	void cascadeFlux_simple_concatenatesFluxes() {
		Flux<String> origin = Flux.just("a", "b");
		Function<String, Flux<String>> nextFunc = combined -> Flux.just(combined.toUpperCase());
		Function<Flux<String>, Mono<String>> aggregator = flux -> flux
			.collect(StringBuilder::new, StringBuilder::append)
			.map(StringBuilder::toString);

		Flux<String> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator);

		StepVerifier.create(result).expectNext("a").expectNext("b").expectNext("AB").verifyComplete();
	}

	@Test
	void cascadeFlux_withPreMiddleEnd_concatenatesAll() {
		Flux<String> origin = Flux.just("data");
		Flux<String> pre = Flux.just("pre");
		Flux<String> middle = Flux.just("mid");
		Flux<String> end = Flux.just("end");

		Function<String, Flux<String>> nextFunc = combined -> Flux.just("next:" + combined);
		Function<Flux<String>, Mono<String>> aggregator = flux -> flux
			.collect(StringBuilder::new, StringBuilder::append)
			.map(StringBuilder::toString);

		Flux<String> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator, pre, middle, end);

		StepVerifier.create(result)
			.expectNext("pre")
			.expectNext("data")
			.expectNext("mid")
			.expectNext("next:data")
			.expectNext("end")
			.verifyComplete();
	}

	@Test
	void cascadeFlux_emptyOrigin_stillRunsPreMiddleEnd() {
		Flux<String> origin = Flux.empty();
		Flux<String> pre = Flux.just("pre");
		Flux<String> middle = Flux.just("mid");
		Flux<String> end = Flux.just("end");

		Function<String, Flux<String>> nextFunc = combined -> Flux.just("next:" + combined);
		Function<Flux<String>, Mono<String>> aggregator = flux -> flux
			.collect(StringBuilder::new, StringBuilder::append)
			.map(StringBuilder::toString);

		Flux<String> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator, pre, middle, end);

		StepVerifier.create(result)
			.expectNext("pre")
			.expectNext("mid")
			.expectNext("next:")
			.expectNext("end")
			.verifyComplete();
	}

	@Test
	void cascadeFlux_withEmptyPreMiddleEnd_justOriginAndNext() {
		Flux<Integer> origin = Flux.just(1, 2, 3);
		Function<Integer, Flux<Integer>> nextFunc = sum -> Flux.just(sum * 10);
		Function<Flux<Integer>, Mono<Integer>> aggregator = flux -> flux.reduce(0, Integer::sum);

		Flux<Integer> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator);

		StepVerifier.create(result).expectNext(1).expectNext(2).expectNext(3).expectNext(60).verifyComplete();
	}

	@Test
	void cascadeFlux_originError_propagatesError() {
		Flux<String> origin = Flux.error(new RuntimeException("origin error"));
		Function<String, Flux<String>> nextFunc = s -> Flux.just("next");
		Function<Flux<String>, Mono<String>> aggregator = flux -> flux
			.collect(StringBuilder::new, StringBuilder::append)
			.map(StringBuilder::toString);

		Flux<String> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator);

		StepVerifier.create(result).expectError(RuntimeException.class).verify();
	}

	@Test
	void cascadeFlux_nextFluxFuncError_propagatesError() {
		Flux<String> origin = Flux.just("a");
		Function<String, Flux<String>> nextFunc = s -> Flux.error(new RuntimeException("next error"));
		Function<Flux<String>, Mono<String>> aggregator = flux -> flux
			.collect(StringBuilder::new, StringBuilder::append)
			.map(StringBuilder::toString);

		Flux<String> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator);

		StepVerifier.create(result).expectNext("a").expectError(RuntimeException.class).verify();
	}

	@Test
	void cascadeFlux_singleElement_worksCorrectly() {
		Flux<String> origin = Flux.just("single");
		Function<String, Flux<String>> nextFunc = s -> Flux.just("processed:" + s);
		Function<Flux<String>, Mono<String>> aggregator = flux -> flux.next();

		Flux<String> result = FluxUtil.cascadeFlux(origin, nextFunc, aggregator);

		StepVerifier.create(result).expectNext("single").expectNext("processed:single").verifyComplete();
	}

	/** 节点结束后才执行的结果处理（可能调用模型修复 JSON）要带上节点的上下文，即使在别的线程上执行。 */
	@Test
	void createStreamingGenerator_resultMapperRunsWithCallerContext() {
		AtomicReference<Span> seen = new AtomicReference<>();
		Flux<?> generator;
		try (Scope ignored = NODE_SPAN.makeCurrent()) {
			generator = FluxUtil.createStreamingGenerator(TestNode.class, new OverAllState(),
					Flux.just(ChatResponseUtil.createResponse("x")), Flux.empty(), Flux.empty(), text -> {
						seen.set(Span.current());
						return Map.of();
					});
		}
		generator.subscribeOn(Schedulers.boundedElastic()).collectList().block();

		assertEquals(NODE_SPAN.getSpanContext(), seen.get().getSpanContext());
		assertFalse(Span.current().getSpanContext().isValid());
	}

	/** 第二段流在第一段结束后才创建（可能再调用模型），要带上调用 cascadeFlux 时的上下文。 */
	@Test
	void cascadeFlux_nextFluxFuncRunsWithCallerContext() {
		AtomicReference<Span> seen = new AtomicReference<>();
		Flux<String> result;
		try (Scope ignored = NODE_SPAN.makeCurrent()) {
			result = FluxUtil.cascadeFlux(Flux.just("a"), (String combined) -> {
				seen.set(Span.current());
				return Flux.just(combined);
			}, flux -> flux.collect(StringBuilder::new, StringBuilder::append).map(StringBuilder::toString));
		}
		result.subscribeOn(Schedulers.boundedElastic()).collectList().block();

		assertEquals(NODE_SPAN.getSpanContext(), seen.get().getSpanContext());
	}

	static class TestNode implements NodeAction {

		@Override
		public Map<String, Object> apply(OverAllState state) {
			return Map.of();
		}

	}

}
