/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.vanslog.spring.data.meilisearch.client.msc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.lang.Nullable;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meilisearch.sdk.exceptions.JsonDecodingException;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.json.GsonJsonHandler;
import com.meilisearch.sdk.json.JsonHandler;
import com.meilisearch.sdk.model.MultiSearchResult;
import com.meilisearch.sdk.model.Results;

/**
 * {@link JsonHandler} adapter for Meilisearch SDK responses.
 * <p>
 * Delegates decoding with the SDK's original result types, then captures pagination and exact-total fields omitted by
 * the 0.21 SDK model alongside the decoded results.
 *
 * @author Junghoon Ban
 */
public final class MeilisearchJsonHandler implements JsonHandler {

	private static final JsonFactory JSON_FACTORY = new JsonFactory();
	private static final ObjectMapper HIT_COMPARISON_MAPPER = new ObjectMapper(JSON_FACTORY);

	private final JsonHandler delegate;
	private final boolean preservesMultiSearchOrder;

	/**
	 * @param delegate configured codec used to encode requests and decode SDK result objects
	 */
	public MeilisearchJsonHandler(JsonHandler delegate) {
		this(delegate, delegate.getClass() == GsonJsonHandler.class);
	}

	private MeilisearchJsonHandler(JsonHandler delegate, boolean preservesMultiSearchOrder) {
		this.delegate = delegate;
		this.preservesMultiSearchOrder = preservesMultiSearchOrder;
	}

	/**
	 * Adapt a codec known to return exactly one decoded multi-search response per wire response in the same order. This
	 * permits positional metadata pairing even when several wire responses decode to indistinguishable SDK results. For
	 * example, the SDK's default Jackson handler preserves this order; do not use this adapter with a custom mapper that
	 * may reorder, filter, or duplicate results.
	 *
	 * @param delegate codec that preserves multi-search result order and cardinality
	 * @return codec to pass to the client or return from its configuration
	 */
	public static MeilisearchJsonHandler preservingMultiSearchOrder(JsonHandler delegate) {
		return new MeilisearchJsonHandler(delegate, true);
	}

	@Override
	public String encode(Object source) throws MeilisearchException {
		return delegate.encode(source);
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T> T decode(Object source, Class<T> clazz, Class<?>... types) throws MeilisearchException {

		if (clazz != Results.class || types == null || types.length != 1 || types[0] != MultiSearchResult.class) {
			return delegate.decode(source, clazz, types);
		}

		T decoded = delegate.decode(source, clazz, types);
		if (!(source instanceof String json) || !(decoded instanceof Results<?> sdkResults)) {
			return decoded;
		}

		Results<MultiSearchResult> results = (Results<MultiSearchResult>) sdkResults;
		MultiSearchResult[] responses = results.getResults();
		if (responses == null || responses.length == 0) {
			return decoded;
		}

		List<MultiSearchResultMetadata> metadata;
		try {
			metadata = readMultiSearchMetadata(json);
		} catch (JsonDecodingException e) {
			// Optional wire metadata must not reject a response accepted by the configured codec.
			return decoded;
		}

		if (preservesMultiSearchOrder && metadata.size() == responses.length) {
			return (T) new MultiSearchResultsWithMetadata(results, metadata);
		}

		List<MultiSearchResultMetadata> matched = matchByQuery(json, metadata, responses);
		return matched.isEmpty() ? decoded : (T) new MultiSearchResultsWithMetadata(results, matched);
	}

	private static List<MultiSearchResultMetadata> matchByQuery(String json, List<MultiSearchResultMetadata> metadata,
			MultiSearchResult[] responses) {

		Set<QueryIdentity> repeated = repeatedQueries(metadata, responses);
		JsonNode wireResults = repeated.isEmpty() ? null : readWireResults(json);

		Map<ResultIdentity, Integer> positions = new HashMap<>();
		for (int index = 0; index < responses.length; index++) {
			ResultIdentity key = decodedIdentity(responses[index], repeated, wireResults != null);
			if (key != null) {
				positions.merge(key, index, (first, duplicate) -> -1);
			}
		}

		MultiSearchResultMetadata[] matched = null;
		int matchCount = 0;
		for (int wireIndex = 0; wireIndex < metadata.size(); wireIndex++) {
			MultiSearchResultMetadata entry = metadata.get(wireIndex);
			QueryIdentity query = new QueryIdentity(entry.indexUid(), entry.query());
			JsonNode hits = null;
			if (repeated.contains(query)) {
				hits = wireResults == null ? null : wireResults.path(wireIndex).path("hits");
				if (hits == null || !hits.isArray()) {
					continue;
				}
			}
			ResultIdentity key = new ResultIdentity(query, hits);
			Integer position = positions.get(key);
			if (position == null || position < 0) {
				continue;
			}
			if (matched == null) {
				matched = new MultiSearchResultMetadata[responses.length];
			}
			if (matched[position] == null) {
				matched[position] = entry;
				matchCount++;
			} else {
				// A repeated wire identity cannot establish which result the codec kept.
				positions.remove(key);
				matched[position] = null;
				matchCount--;
			}
		}
		return matchCount == 0 ? List.of() : Arrays.asList(matched);
	}

	@Nullable
	private static JsonNode readWireResults(String json) {
		try {
			return HIT_COMPARISON_MAPPER.readTree(json).path("results");
		} catch (IOException e) {
			return null;
		}
	}

	@Nullable
	private static ResultIdentity decodedIdentity(MultiSearchResult response, Set<QueryIdentity> repeated,
			boolean canCompareHits) {

		QueryIdentity query = new QueryIdentity(response.getIndexUid(), response.getQuery());
		if (query.indexUid() == null) {
			return null;
		}
		if (!repeated.contains(query)) {
			return new ResultIdentity(query, null);
		}
		if (!canCompareHits || response.getHits() == null) {
			return null;
		}

		try {
			return new ResultIdentity(query, HIT_COMPARISON_MAPPER.valueToTree(response.getHits()));
		} catch (IllegalArgumentException e) {
			// A custom codec may return hit values that cannot be projected back to JSON.
			return null;
		}
	}

	private static Set<QueryIdentity> repeatedQueries(List<MultiSearchResultMetadata> metadata,
			MultiSearchResult[] responses) {

		Set<QueryIdentity> seen = new HashSet<>();
		Set<QueryIdentity> repeated = new HashSet<>();
		for (MultiSearchResultMetadata entry : metadata) {
			QueryIdentity query = new QueryIdentity(entry.indexUid(), entry.query());
			if (!seen.add(query)) {
				repeated.add(query);
			}
		}
		seen.clear();
		for (MultiSearchResult response : responses) {
			QueryIdentity query = new QueryIdentity(response.getIndexUid(), response.getQuery());
			if (!seen.add(query)) {
				repeated.add(query);
			}
		}
		return repeated;
	}

	private record QueryIdentity(@Nullable String indexUid, @Nullable String query) {
	}

	private record ResultIdentity(QueryIdentity query, @Nullable JsonNode hits) {
	}

	/**
	 * Projects response metadata while streaming past hits, avoiding a second materialized copy of hit documents.
	 */
	private static List<MultiSearchResultMetadata> readMultiSearchMetadata(String json) {

		List<MultiSearchResultMetadata> metadata = new ArrayList<>();
		try (JsonParser parser = JSON_FACTORY.createParser(json)) {
			if (parser.nextToken() != JsonToken.START_OBJECT) {
				return metadata;
			}
			JsonToken token;
			while ((token = parser.nextToken()) != null && token != JsonToken.END_OBJECT) {
				if (parser.currentToken() == JsonToken.FIELD_NAME && "results".equals(parser.currentName())) {
					if (parser.nextToken() == JsonToken.START_ARRAY) {
						JsonToken resultToken;
						while ((resultToken = parser.nextToken()) != null && resultToken != JsonToken.END_ARRAY) {
							if (parser.currentToken() == JsonToken.START_OBJECT) {
								metadata.add(readResultMetadata(parser));
							} else {
								parser.skipChildren();
								metadata.add(new MultiSearchResultMetadata(null, null, null, null, null, null, null, null, null, null));
							}
						}
						if (resultToken == null) {
							throw new JsonDecodingException("The multi-search response results array was incomplete.");
						}
					} else {
						parser.skipChildren();
					}
				} else {
					parser.skipChildren();
				}
			}
			if (token == null) {
				throw new JsonDecodingException("The multi-search response object was incomplete.");
			}
			return metadata;
		} catch (IOException e) {
			throw new JsonDecodingException(e);
		}
	}

	private static MultiSearchResultMetadata readResultMetadata(JsonParser parser) throws IOException {

		Integer processingTimeMs = null;
		String query = null;
		String indexUid = null;
		Long totalHits = null;
		Long estimatedTotalHits = null;
		Integer page = null;
		Integer hitsPerPage = null;
		Integer totalPages = null;
		Integer offset = null;
		Integer limit = null;

		JsonToken token;
		while ((token = parser.nextToken()) != null && token != JsonToken.END_OBJECT) {
			if (parser.currentToken() != JsonToken.FIELD_NAME) {
				parser.skipChildren();
				continue;
			}

			String field = parser.currentName();
			JsonToken valueToken = parser.nextToken();
			if (valueToken == null) {
				throw new JsonDecodingException("The multi-search result object was incomplete.");
			}
			switch (field) {
				case "processingTimeMs" -> processingTimeMs = readInteger(parser, valueToken);
				case "query" -> query = readString(parser, valueToken);
				case "indexUid" -> indexUid = readString(parser, valueToken);
				case "totalHits" -> totalHits = readLong(parser, valueToken);
				case "estimatedTotalHits" -> estimatedTotalHits = readLong(parser, valueToken);
				case "page" -> page = readInteger(parser, valueToken);
				case "hitsPerPage" -> hitsPerPage = readInteger(parser, valueToken);
				case "totalPages" -> totalPages = readInteger(parser, valueToken);
				case "offset" -> offset = readInteger(parser, valueToken);
				case "limit" -> limit = readInteger(parser, valueToken);
				default -> parser.skipChildren();
			}
		}
		if (token == null) {
			throw new JsonDecodingException("The multi-search result object was incomplete.");
		}

		return new MultiSearchResultMetadata(processingTimeMs, query, indexUid, totalHits, estimatedTotalHits, page,
				hitsPerPage, totalPages, offset, limit);
	}

	@Nullable
	private static Integer readInteger(JsonParser parser, JsonToken token) throws IOException {
		if (token == JsonToken.VALUE_NUMBER_INT) {
			return parser.getIntValue();
		}
		parser.skipChildren();
		return null;
	}

	@Nullable
	private static Long readLong(JsonParser parser, JsonToken token) throws IOException {
		if (token == JsonToken.VALUE_NUMBER_INT) {
			return parser.getLongValue();
		}
		parser.skipChildren();
		return null;
	}

	@Nullable
	private static String readString(JsonParser parser, JsonToken token) throws IOException {
		if (token == JsonToken.VALUE_STRING) {
			return parser.getText();
		}
		parser.skipChildren();
		return null;
	}
}
