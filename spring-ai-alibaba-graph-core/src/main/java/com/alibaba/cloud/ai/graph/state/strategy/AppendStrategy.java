/*
 * Copyright 2024-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.state.strategy;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.state.AppenderChannel;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;


public class AppendStrategy implements KeyStrategy {

	private boolean allowDuplicate = true;

	public AppendStrategy() {
	}

	public AppendStrategy(boolean allowDuplicate) {
		this.allowDuplicate = allowDuplicate;
	}

	public boolean allowsDuplicates() {
		return allowDuplicate;
	}

	@Override
	public Object apply(Object oldValue, Object newValue) {
		if (newValue == null) {
			return oldValue;
		}

		if( newValue instanceof ReplaceAllWith<?> replaceAll ) {
			return new ArrayList<>(replaceAll.newValues());
		}

		if (oldValue instanceof Optional<?> oldValueOptional) {
			oldValue = oldValueOptional.orElse(null);
		}

		boolean oldValueIsScalar = oldValue != null && !(oldValue instanceof Collection<?>)
				&& !oldValue.getClass().isArray();
		if (oldValueIsScalar) {
			oldValue = new ArrayList<>(List.of(oldValue));
		}

		boolean oldValueIsList = oldValue instanceof List<?>;

		if (newValue instanceof AppenderChannel.RemoveIdentifier<?>) {
			if (!oldValueIsList) {
				return oldValue;
			}
			var result = new ArrayList<>((List<Object>) oldValue);
			removeFromList(result, (AppenderChannel.RemoveIdentifier) newValue);
			return new ArrayList<>(result);
		}

		List<Object> list = null;
		if (newValue instanceof List) {
			list = new ArrayList<>((List<?>) newValue);
		}
		else if (newValue.getClass().isArray()) {
			list = Arrays.asList((Object[]) newValue);
		}
		else if (newValue instanceof Collection) {
			list = new ArrayList<>((Collection<?>) newValue);
		}
		else if (oldValueIsScalar) {
			// Merge two scalars through the batch path to honor the duplicate policy.
			list = List.of(newValue);
		}

		if (oldValueIsList) {
			List<Object> oldList = (List<Object>) oldValue;
			if (list != null) {
				if (list.isEmpty()) {
					return oldValue;
				}
				if (oldValueIsList) {
					var result = evaluateRemoval((List<Object>) oldValue, list);
					if (allowDuplicate) {
						return Stream.concat(result.oldValues().stream(), result.newValues()
										.stream())
								.collect(Collectors.toList());
					} else {
						return Stream.concat(result.oldValues().stream(), result.newValues()
										.stream())
								.distinct()
								.collect(Collectors.toList());
					}
				}
				oldList.addAll(list);
			}
			else {
				var result = new ArrayList<>(oldList);
				result.add(newValue);
				return result;
			}
			return oldList;
		}
		else {
			ArrayList<Object> arrayResult = new ArrayList<>();
			if (list != null) {
				var values = list.stream().filter(value -> !(value instanceof AppenderChannel.RemoveIdentifier<?>));
				if (!allowDuplicate) {
					values = values.distinct();
				}
				values.forEach(arrayResult::add);
			}
			else {
				arrayResult.add(newValue);
			}
			return arrayResult;
		}
	}

	private static void removeFromList(List<Object> result, AppenderChannel.RemoveIdentifier<Object> removeIdentifier) {
		for (int i = 0; i < result.size(); i++) {
			if (removeIdentifier.compareTo(result.get(i), i) == 0) {
				result.remove(i);
				break;
			}
		}
	}

	private static AppenderChannel.RemoveData<Object> evaluateRemoval(List<Object> oldValues, List<?> newValues) {

		final var result = new AppenderChannel.RemoveData<>(oldValues, newValues);

		newValues.stream().filter(value -> value instanceof AppenderChannel.RemoveIdentifier<?>).forEach(value -> {
			result.newValues().remove(value);
			var removeIdentifier = (AppenderChannel.RemoveIdentifier<Object>) value;
			removeFromList(result.oldValues(), removeIdentifier);

		});
		return result;

	}

}
