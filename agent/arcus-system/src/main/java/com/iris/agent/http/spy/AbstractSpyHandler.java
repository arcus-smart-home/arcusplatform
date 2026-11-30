/*
 * Copyright 2019 Arcus Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.iris.agent.http.spy;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import com.iris.agent.http.HttpHandler;
import com.iris.agent.http.HttpServerRequest;
import com.iris.agent.http.HttpServerResponse;
import com.iris.agent.http.tpl.TemplateEngine;
import com.iris.agent.spy.SpyPlugIn;
import com.iris.agent.spy.SpyService;

/**
 * A spy page set: "?p=name" picks a page this handler added, or else the spy
 * plug-in with that page name; no "p" picks the default page.
 */
public abstract class AbstractSpyHandler implements HttpHandler {
	private static final String DEFAULT_PAGE = "*";

	private final Map<String, Function<HttpServerRequest, Object>> pages = new HashMap<>();

	@Override
	public HttpServerResponse handle(HttpServerRequest req) {
		String pageName = pageName(req);
		return HttpServerResponse.ok(contentType(pageName), transform(pageName, loadPage(pageName, req)));
	}

	protected void addDefaultPage(Function<HttpServerRequest, Object> pageLoader) {
		pages.put(DEFAULT_PAGE, pageLoader);
	}

	protected void addPage(String pageName, Function<HttpServerRequest, Object> pageLoader) {
		pages.put(pageName.toLowerCase(), pageLoader);
	}

	protected String contentType(String pageName) {
		return HttpServerResponse.TEXT_HTML;
	}
	
	protected String transform(String pageName, Object value) {
		return value != null ? value.toString() : "";
	}
	
	protected String render(String templateName) {
		return TemplateEngine.instance().render(templateName);
	}
	
	protected String render(String templateName, Map<String, Supplier<Object>> context) {
	   return TemplateEngine.instance().render(templateName, context);
	}
	
	private String pageName(HttpServerRequest req) {
		String page = req.getParameter("p");
		return page != null ? page.toLowerCase() : DEFAULT_PAGE;
	}

	private Object loadPage(String pageName, HttpServerRequest req) {
		if (pages.containsKey(pageName)) {
			return pages.get(pageName).apply(req);
		}
		else {
			SpyPlugIn plugin = SpyService.INSTANCE.getPlugInByPage(pageName);
			if (plugin != null) {
			   return plugin.apply(req);
			}
		}
		return "";
	}
	
}

