package uniqorn.git;

import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.StringUtils;
import uniqorn.Api;
import uniqorn.Endpoint;
import uniqorn.Workspace;

public class GitEndpoint extends Endpoint
{
	public static class Type extends Endpoint.Type implements Closeable
	{
		/**
		 * Delete cascade
		 */
		public void close()
		{
			if( api() != null )
			{
				Registry.of(StringUtils.toLowerCase(Api.class)).remove(api().id());
				api(null);
			}
		}
		
		/**
		 * Returns the source code for this endpoint
		 * @return the source code for this endpoint
		 */
		public String code()
		{
			return new String(Bare.object(valueOf("sha").asString()).b, StandardCharsets.ISO_8859_1);
		}
		
		/**
		 * Recompile the current version of the file if the SHA differs
		 */
		public synchronized void updateHead() throws Exception
		{
			String sha = Bare.findFile(valueOf("path").asString());
			if( sha == null )
			{
				// the file does not exist anymore
				// this endpoint should not exist
				internal(false);
				Registry.of(Endpoint.class).remove(this);
				Manager.of(Logger.class).config(Endpoint.class, "Cannot recompile endpoint {} for {} with missing file. Endpoint removed.", id(), valueOf("path").asString());
				return;
			}
			
			if( sha.equals(valueOf("sha").asString()) && api() != null && api().api() != null ) 
			{
				Manager.of(Logger.class).config(Endpoint.class, "Skip recompile endpoint {} for {} already up to date", id(), valueOf("path").asString());
				return; // not updated
			}
			
			// update current sha
			parameter("sha", sha);
			
			Manager.of(Logger.class).config(Endpoint.class, "Recompile endpoint {} for {}", id(), valueOf("path").asString());
			updateHead(new String(Bare.object(sha).b, StandardCharsets.ISO_8859_1));
		}
		
		/**
		 * Update the code and attempt a compile.
		 * The head is only updated if compilation succeeds.
		 * @param code the code
		 */
		public synchronized void updateHead(String code) throws Exception
		{
			// ======================
			// FIRST COMPILE
			aeonics.http.Endpoint.Type jit = Registry.of(aeonics.http.Endpoint.class).get((e) -> e != null && e.url() != null && e.url().equals("/api/admin/jit/entity"));
			
			if( jit == null )
				throw new IllegalStateException("Publishing is not possible at this time");
			
			// we need to strip the package declaration and prefix the imports
			String sanitizedCode = IMPORTS + PACKAGE.matcher(code).replaceFirst("");
			Data result = null;
			try
			{
				result = jit.<aeonics.http.Endpoint.Rest.Type>cast().process(Data.map().put("code", sanitizedCode));
			}
			catch(HttpException e)
			{
				Manager.of(Logger.class).config(Api.class, "Deploy failure for {} because of {}", 
					valueOf("path").asString(), 
					e.data.get("error").asString("message"));
				throw e;
			}
			String id = result.asString("entity_id");

			// ======================
			// THEN SUBSTITUTE API
			if( api() != null )
				Registry.of(StringUtils.toLowerCase(Api.class)).remove(api().id());
			api(Registry.of(StringUtils.toLowerCase(Api.class)).get(id));
			
			// ======================
			// THEN CLEANUP THE DYNAMIC
			Registry.of("aeonics.jit.dynamic").remove(result.asString("id"));
			
			Manager.of(Logger.class).config(Api.class, "Deploy success for {} deployed as {}", valueOf("path").asString(), fullPath());
		}
		
		/**
		 * Attempts to fetch the containing workspace for this endpoint
		 * @return the workspace or null if not found
		 */
		public Workspace.Type workspace()
		{
			for( Workspace.Type w : Registry.of(Workspace.class) )
				if( w.hasRelation("endpoints", this) )
					return w;
			return null;
		}
		
		/**
		 * Attempts to return the full path of this endpoint
		 * @return the full path of this endpoint or an empty string if the endpoint is not compiled
		 */
		public String fullPath()
		{
			Api api = api();
			if( api == null ) return "";
			aeonics.http.Endpoint.Type endpoint = api.api();
			if( endpoint == null ) return "";
			Workspace.Type workspace = workspace();
			
			return endpoint.method() + " " + 
				Manager.of(Config.class).get(Api.class, "prefix").asString() + 
				(workspace == null ? "" : workspace.valueOf("prefix").asString()) +
				endpoint.url();
		}
	}
	
	protected Class<? extends Endpoint.Type> defaultTarget() { return GitEndpoint.Type.class; }
	protected Supplier<? extends Endpoint.Type> defaultCreator() { return GitEndpoint.Type::new; }

	@Override
	public Template<? extends Endpoint.Type> template()
	{
		return super.template()
			.summary("Endpoint")
			.description("An endpoint is backed by the internal GIT repository.")
			//.add(new Parameter("enabled")) : inherited
			.add(new Parameter("path")
				.summary("Path")
				.description("The path to the source file.")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("sha")
				.summary("SHA")
				.description("The SHA identifier of the source file version.")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ALPHANUM)
				.optional(false))
			.removeRelationship("head")
			.removeRelationship("versions")
			;
	}
}
