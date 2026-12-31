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
package io.vanslog.spring.data.meilisearch.client;

import static org.assertj.core.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.meilisearch.sdk.IndexSearchRequest;
import com.meilisearch.sdk.MultiSearchRequest;
import com.meilisearch.sdk.exceptions.JsonDecodingException;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.json.GsonJsonHandler;
import com.meilisearch.sdk.json.JacksonJsonHandler;
import com.meilisearch.sdk.json.JsonHandler;
import com.meilisearch.sdk.model.MultiSearchResult;
import com.meilisearch.sdk.model.Results;
import com.sun.net.httpserver.HttpServer;

import io.vanslog.spring.data.meilisearch.client.msc.MeilisearchJsonHandler;
import io.vanslog.spring.data.meilisearch.client.msc.ResponseConverter;
import io.vanslog.spring.data.meilisearch.core.SearchHits;
import io.vanslog.spring.data.meilisearch.core.SearchResponseMetadata;
import io.vanslog.spring.data.meilisearch.core.SearchResponseTotalHitsRelation;
import io.vanslog.spring.data.meilisearch.core.TotalHitsRelation;

/**
 * Tests the blocking SDK multi-search response decoder.
 *
 * @author Junghoon Ban
 */
class MeilisearchClientMultiSearchMetadataTests {

	private static final String MULTI_SEARCH_RESPONSE = """
			{
			  "results": [
			    {
			      "hits": [],
			      "processingTimeMs": 13,
			      "query": "exact",
			      "indexUid": "movies",
			      "totalHits": 5,
			      "page": 1,
			      "hitsPerPage": 1,
			      "totalPages": 5
			    },
			    {
			      "hits": [],
			      "processingTimeMs": 14,
			      "query": "estimated",
			      "indexUid": "movies",
			      "estimatedTotalHits": 7,
			      "offset": 0,
			      "limit": 10
			    }
			  ]
			}
			""";

	@Test // GH-284
	void shouldPreserveExactAndEstimatedMetadataWithDefaultJsonHandler() throws IOException, MeilisearchException {
		assertMetadata(new GsonJsonHandler());
	}

	@Test // GH-284
	void shouldPreserveExactAndEstimatedMetadataWithConfiguredJsonHandler() throws IOException, MeilisearchException {
		assertMetadata(MeilisearchJsonHandler.preservingMultiSearchOrder(new JacksonJsonHandler()));
	}

	@ParameterizedTest // GH-284
	@ValueSource(ints = { 21, -1 })
	void shouldPreserveCustomSdkResultDeserializationAndPaginationMetadata(int decodedTime) throws Exception {
		ObjectMapper delegate = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
		SimpleModule module = new SimpleModule();
		module.addDeserializer(MultiSearchResult.class, new JsonDeserializer<MultiSearchResult>() {
			@Override
			public MultiSearchResult deserialize(JsonParser parser, DeserializationContext context) throws IOException {
				ObjectNode tree = parser.readValueAsTree();
				tree.put("processingTimeMs", decodedTime);
				MultiSearchResult result = delegate.treeToValue(tree, MultiSearchResult.class);
				result.getHits().forEach(hit -> hit.put("title", hit.get("title").toString().toUpperCase(Locale.ROOT)));
				return result;
			}
		});
		JsonHandler handler = MeilisearchJsonHandler.preservingMultiSearchOrder(new JacksonJsonHandler(
				new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).registerModule(module)));
		HttpServer server = serverRespondingWith("""
				{"results":[{"hits":[{"id":"one","title":"wire title"}],
				"query":"wire","indexUid":"movies","totalHits":7,"page":2,"hitsPerPage":1,"totalPages":7}]}
				""");
		try {
			ClientConfiguration configuration = ClientConfiguration.builder()
					.connectedTo("http://127.0.0.1:" + server.getAddress().getPort()).withApiKey("test-key").build();
			MeilisearchClient client = new MeilisearchClient(configuration, handler);
			MultiSearchRequest request = new MultiSearchRequest();
			request.addQuery(IndexSearchRequest.builder().indexUid("movies").q("wire").page(2).hitsPerPage(1).build());

			SearchHits<MetadataMovie> hits = new ResponseConverter().mapResults(client.multiSearch(request),
					MetadataMovie.class);

			assertThat(hits.getSearchHit(0).getContent().title()).isEqualTo("WIRE TITLE");
			assertThat(hits.getTotalHits()).isEqualTo(1);
			assertThat(hits.getTotalHitsRelation()).isEqualTo(TotalHitsRelation.OFF);
			assertThat(hits.getExecutionDuration().toMillis()).isEqualTo(decodedTime);
			SearchResponseMetadata metadata = hits.getResponseMetadata().get(0);
			assertThat(metadata.getProcessingTimeMs()).isNull();
			assertThat(metadata.getTotalHits()).isEqualTo(7L);
			assertThat(metadata.getEstimatedTotalHits()).isNull();
			assertThat(metadata.getPage()).isEqualTo(2);
			assertThat(metadata.getHitsPerPage()).isEqualTo(1);
			assertThat(metadata.getTotalPages()).isEqualTo(7);
		} finally {
			server.stop(0);
		}
	}

	@Test // GH-284
	void shouldPreserveConfiguredDecoderOrderWithoutGuessingWirePages() throws Exception {
		JsonHandler handler = rearrangingJacksonHandler(results -> results.add(results.remove(0)));
		SearchHits<MetadataMovie> hits = decodeTwoResults(handler, "second");

		assertThat(hits.getSearchHit(0).getContent().id()).isEqualTo("two");
		assertThat(hits.getSearchHit(1).getContent().id()).isEqualTo("one");
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getPage).containsOnlyNulls();
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getTotalHits).containsOnlyNulls();
	}

	@Test // GH-284
	void shouldNotAttachADroppedPagesMetadataToTransformedHits() throws Exception {
		JsonHandler handler = rearrangingJacksonHandler(results -> {
			results.remove(0);
			((ArrayNode) results.get(0).get("hits")).remove(1);
		});
		SearchHits<MetadataMovie> hits = decodeResults(handler, "first", """
				{"results":[
				  {"hits":[{"id":"one"}],"query":"same","indexUid":"first","totalHits":7,"page":2,"hitsPerPage":1},
				  {"hits":[{"id":"one"},{"id":"two"}],"query":"same","indexUid":"first","totalHits":11,"page":4,"hitsPerPage":2}
				]}
				""");

		assertThat(hits.getSearchHits()).hasSize(1);
		assertThat(hits.getSearchHit(0).getContent().id()).isEqualTo("one");
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getPage).containsOnlyNulls();
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getHitsPerPage).containsOnlyNulls();
	}

	@Test // GH-286
	void shouldPreserveHitMetadataAndPaginationInTheSameFlattenedResponse() throws Exception {
		SearchHits<MetadataMovie> result = decodeResults(new GsonJsonHandler(), "first", """
				{"results":[
				  {"hits":[{"id":"one","title":"First",
				            "_formatted":{"title":"<em>First</em>"},
				            "_matchesPosition":{"title":[{"start":0,"length":5}]},
				            "_rankingScore":0.9,"_rankingScoreDetails":{"words":{"score":1}}}],
				   "query":"same","indexUid":"first","totalHits":7,"page":2,"hitsPerPage":1},
				  {"hits":[{"id":"two","title":"Second","_formatted":{"title":"<em>Second</em>"},"_rankingScore":0.5}],
				   "query":"same","indexUid":"first","totalHits":7,"page":4,"hitsPerPage":1}
				]}
				""");

		assertThat(result.getSearchHits()).hasSize(2);
		assertThat(result.getSearchHit(0).getContent().title()).isEqualTo("First");
		assertThat(result.getSearchHit(0).getFormattedFields()).containsEntry("title", "<em>First</em>");
		assertThat(result.getSearchHit(0).getMatchesPosition()).containsKey("title");
		assertThat(result.getSearchHit(0).getRankingScore()).isEqualTo(0.9);
		assertThat(result.getSearchHit(0).getRankingScoreDetails()).containsKey("words");
		assertThat(result.getSearchHit(1).getFormattedFields()).containsEntry("title", "<em>Second</em>");
		assertThat(result.getSearchHit(1).getRankingScore()).isEqualTo(0.5);
		assertThat(result.getResponseMetadata()).extracting(SearchResponseMetadata::getFirstHitIndex,
				SearchResponseMetadata::getPage, SearchResponseMetadata::getTotalHits)
				.containsExactly(tuple(0, 2, 7L), tuple(1, 4, 7L));
		assertThat(result.getTotalHits()).isEqualTo(2);
		assertThat(result.getTotalHitsRelation()).isEqualTo(TotalHitsRelation.OFF);
	}

	@Test // GH-284
	void shouldKeepWireOrderForRepeatedQueriesWithTheStockDecoder() throws Exception {
		SearchHits<MetadataMovie> hits = decodeTwoResults(new GsonJsonHandler(), "first");

		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getPage).containsExactly(2, 4);
	}

	@Test // GH-284
	void shouldPreserveWireOrderForIndistinguishableEmptyJacksonPages() throws Exception {
		JsonHandler handler = MeilisearchJsonHandler.preservingMultiSearchOrder(new JacksonJsonHandler());
		SearchHits<MetadataMovie> hits = decodeResults(handler, "first", emptyResponses(0, 0));

		assertThat(hits.getSearchHits()).isEmpty();
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getPage).containsExactly(2, 4);
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getTotalHits).containsExactly(1L, 1L);
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getTotalPages).containsExactly(1, 1);
	}

	@Test // GH-284
	void shouldKeepPaginationForIdenticalNonemptyHitsWithAnOrderPreservingJacksonHandler() throws Exception {
		JsonHandler handler = MeilisearchJsonHandler.preservingMultiSearchOrder(new JacksonJsonHandler());
		SearchHits<MetadataMovie> hits = decodeTwoResults(handler, "first", "one", "first");

		assertThat(hits.getSearchHits()).hasSize(2);
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getPage).containsExactly(2, 4);
		assertThat(hits.getResponseMetadata()).extracting(SearchResponseMetadata::getTotalHits).containsExactly(7L, 11L);
	}

	@Test // GH-284
	void shouldNotGuessPagesForIndistinguishableEmptyResultsFromACustomDecoder() throws Exception {
		SearchHits<MetadataMovie> hits = decodeResults(rearrangingJacksonHandler(results -> results.add(results.remove(0))),
				"first", emptyResponses(0, 0));

		assertThat(hits.getSearchHits()).isEmpty();
		assertThat(hits.getResponseMetadata()).hasSize(2).extracting(SearchResponseMetadata::getPage).containsOnlyNulls();
	}

	private static String emptyResponses(int firstTime, int secondTime) {
		return """
				{"results":[
				  {"hits":[],"query":"same","indexUid":"first","processingTimeMs":%d,"totalHits":1,"page":2,"totalPages":1},
				  {"hits":[],"query":"same","indexUid":"first","processingTimeMs":%d,"totalHits":1,"page":4,"totalPages":1}
				]}
				""".formatted(firstTime, secondTime);
	}

	private static JsonHandler rearrangingJacksonHandler(Consumer<ArrayNode> rearrange) {
		ObjectMapper mapper = new ObjectMapper();
		return new JacksonJsonHandler() {
			@Override
			public <T> T decode(Object source, Class<T> type, Class<?>... parameters) throws MeilisearchException {
				if (type == Results.class && parameters.length == 1 && parameters[0] == MultiSearchResult.class) {
					try {
						JsonNode response = mapper.readTree((String) source);
						rearrange.accept((ArrayNode) response.get("results"));
						source = mapper.writeValueAsString(response);
					} catch (IOException e) {
						throw new JsonDecodingException(e);
					}
				}
				return super.decode(source, type, parameters);
			}
		};
	}

	private static SearchHits<MetadataMovie> decodeTwoResults(JsonHandler handler, String secondIndex) throws Exception {
		return decodeTwoResults(handler, secondIndex, "two", "second");
	}

	private static SearchHits<MetadataMovie> decodeTwoResults(JsonHandler handler, String secondIndex, String secondId,
			String secondTitle) throws Exception {
		return decodeResults(handler, secondIndex,
				"""
						{"results":[
						  {"hits":[{"id":"one","title":"first"}],"query":"same","indexUid":"first","totalHits":7,"page":2,"totalPages":7},
						  {"hits":[{"id":"%s","title":"%s"}],"query":"same","indexUid":"%s","totalHits":11,"page":4,"totalPages":11}
						]}
						"""
						.formatted(secondId, secondTitle, secondIndex));
	}

	private static SearchHits<MetadataMovie> decodeResults(JsonHandler handler, String secondIndex, String response)
			throws Exception {
		HttpServer server = serverRespondingWith(response);
		try {
			ClientConfiguration configuration = ClientConfiguration.builder()
					.connectedTo("http://127.0.0.1:" + server.getAddress().getPort()).withApiKey("test-key").build();
			MeilisearchClient client = new MeilisearchClient(configuration, handler);
			MultiSearchRequest request = new MultiSearchRequest();
			request.addQuery(IndexSearchRequest.builder().indexUid("first").q("same").page(2).build());
			request.addQuery(IndexSearchRequest.builder().indexUid(secondIndex).q("same").page(4).build());
			return new ResponseConverter().mapResults(client.multiSearch(request), MetadataMovie.class);
		} finally {
			server.stop(0);
		}
	}

	public record MetadataMovie(String id, String title) {
	}

	@Test // GH-284
	void shouldKeepTheSdkEmptyMultiSearchResultReturn() throws Exception {
		HttpServer server = serverRespondingWith("{\"results\":[]}");
		try {
			ClientConfiguration configuration = ClientConfiguration.builder()
					.connectedTo("http://127.0.0.1:" + server.getAddress().getPort()).withApiKey("test-key").build();
			MeilisearchClient client = new MeilisearchClient(configuration, new GsonJsonHandler());

			Results<MultiSearchResult> results = client.multiSearch(new MultiSearchRequest());

			assertThat(results.getResults()).isEmpty();
			assertThat(new ResponseConverter().mapResults(results, MetadataMovie.class).getExecutionDuration()).isZero();
		} finally {
			server.stop(0);
		}
	}

	private static void assertMetadata(JsonHandler jsonHandler) throws IOException, MeilisearchException {
		HttpServer server = serverRespondingWith(MULTI_SEARCH_RESPONSE);

		try {
			ClientConfiguration configuration = ClientConfiguration.builder()
					.connectedTo("http://127.0.0.1:" + server.getAddress().getPort()).withApiKey("test-key").build();
			MeilisearchClient client = new MeilisearchClient(configuration, jsonHandler);
			MultiSearchRequest request = new MultiSearchRequest();
			request.addQuery(IndexSearchRequest.builder().indexUid("movies").q("exact").page(1).hitsPerPage(1).build());
			request.addQuery(IndexSearchRequest.builder().indexUid("movies").q("estimated").offset(0).limit(10).build());
			Results<MultiSearchResult> sdkResults = client.multiSearch(request);
			SearchHits<String> searchHits = new ResponseConverter().mapResults(sdkResults, String.class);

			assertThat(searchHits.getSearchHits()).isEmpty();
			assertThat(searchHits.getTotalHits()).isZero();
			assertThat(searchHits.getTotalHitsRelation()).isEqualTo(TotalHitsRelation.OFF);
			assertThat(searchHits.getResponseMetadata()).hasSize(2);

			SearchResponseMetadata exact = searchHits.getResponseMetadata().get(0);
			assertThat(exact.getQueryIndex()).isZero();
			assertThat(exact.getTotalHits()).isEqualTo(5L);
			assertThat(exact.getEstimatedTotalHits()).isNull();
			assertThat(exact.getTotalHitsRelation()).isEqualTo(SearchResponseTotalHitsRelation.EQUAL_TO);
			assertThat(exact.getPage()).isEqualTo(1);
			assertThat(exact.getHitsPerPage()).isEqualTo(1);
			assertThat(exact.getTotalPages()).isEqualTo(5);

			SearchResponseMetadata estimated = searchHits.getResponseMetadata().get(1);
			assertThat(estimated.getQueryIndex()).isEqualTo(1);
			assertThat(estimated.getTotalHits()).isNull();
			assertThat(estimated.getEstimatedTotalHits()).isEqualTo(7L);
			assertThat(estimated.getTotalHitsRelation()).isEqualTo(SearchResponseTotalHitsRelation.ESTIMATED);
			assertThat(estimated.getPage()).isNull();
			assertThat(estimated.getOffset()).isZero();
			assertThat(estimated.getLimit()).isEqualTo(10);
		} finally {
			server.stop(0);
		}
	}

	private static HttpServer serverRespondingWith(String responseBody) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/multi-search", exchange -> {
			byte[] response = responseBody.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, response.length);
			try (OutputStream body = exchange.getResponseBody()) {
				body.write(response);
			}
		});
		server.start();
		return server;
	}

}
