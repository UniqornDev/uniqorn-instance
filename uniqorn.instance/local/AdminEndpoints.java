package local;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import aeonics.data.Data;
import aeonics.entity.Database;
import aeonics.entity.Registry;
import aeonics.entity.Step;
import aeonics.entity.Storage;
import aeonics.entity.Step.Origin;
import aeonics.entity.security.Group;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Role;
import aeonics.entity.security.User;
import aeonics.http.HttpException;
import aeonics.http.Endpoint;
import aeonics.http.Endpoint.Rest;
import aeonics.Boot;
import aeonics.manager.Config;
import aeonics.manager.Executor;
import aeonics.manager.Lifecycle;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Scheduler;
import aeonics.manager.Security;
import aeonics.manager.Snapshot;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.util.Http;
import aeonics.util.StringUtils;

@SuppressWarnings("unused")
public class AdminEndpoints
{
	public static void register()
	{
		/* nothing to do here */
	}
	
	/**
	 * Checks the credentials of the superadmin, both factors
	 * @return the superadmin
	 */
	private static User.Type checkCredentials(String password, Data mfa)
	{
		Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
		if( provider == null ) throw new HttpException(500, "Security provider unavailable");
		
		// throttled like a login, success is only recorded once both factors passed
		String login = Manager.of(Config.class).get(Security.class, "defaultadmin").asString().strip();
		User.Type u = Manager.of(Security.class).authenticate(provider, Data.map().put("username", login).put("password", password));
		if( !u.hasRole(Role.SUPERADMIN) )
		{
			if( u != User.ANONYMOUS ) Manager.of(Security.class).recordFailedAuthentication(u.id());
			throw new HttpException(400, "Invalid credentials");
		}

		// the confirmation records the failure, or the success of both factors
		if( !Manager.of(Security.class).confirm(u, mfa) )
			throw new HttpException(400, "Invalid multifactor confirmation");
		return u;
	}
	
	private static final Endpoint.Rest.Type account = new Endpoint.Rest() { }
		.template()
		.summary("Create account")
		.description("This endpoint can be used to create a manager account.")
		.add(ManagerEndpoints.loginParameter(false))
		.add(new Parameter("name")
			.summary("Display name")
			.description("The user display name")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.max(100))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code.")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.optional(false)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			String auth = request.content().get("headers").asString("authorization");
			if( !auth.startsWith("Bearer ") ) throw new HttpException(401, "Unauthorized");
			User.Type admin = checkCredentials(auth.substring(7), data.get("mfa"));
			
			// the users quota counts the managers and the contributors, never the superadmin
			if( Registry.of(User.class).filter(u -> !u.hasRole(Role.SUPERADMIN) && (u.hasRole(uniqorn.internal.Globals.ROLE_MANAGER)
				|| u.hasRole(uniqorn.internal.Globals.ROLE_CONTRIBUTOR))).size() >= Manager.of(Config.class).get(uniqorn.Api.class, "users").asInt() )
				throw new HttpException(429, "Maximum number of users reached");

			// the login is the name of the user, trimmed then checked against its parameter limits, unique in any letter case
			data.put("login", ManagerEndpoints.checkLogin(data.asString("login"), null));

			Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
			
			User.Type manager;
			try
			{
				manager = Factory.of(User.class).get(User.class).create(Data.map()
					.put("name", data.asString("login"))
					.put("parameters", Data.map().put("display_name", data.asString("name"))));
			}
			catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
			manager.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_MANAGER))
				.addRelation("groups", Group.USERS);
			
			String password = Manager.of(Security.class).randomHash();
			provider.join(Data.map().put("password", password).put("username", manager.name()), manager);
			Manager.of(Logger.class).audit(Security.class, "User {} created as manager by {}", manager.name(), admin.name());
			
			// do a snapshot now
			Manager.of(Snapshot.class).create("auto");

			return Data.map().put("success", true).put("password", password);
		})
		.url("/account")
		.method("POST")
		;
		
	private static final Endpoint.Rest.Type dns = new Endpoint.Rest() { }
		.template()
		.summary("Update DNS")
		.description("Update the OIDC issuer to match the new instance DNS and take a snapshot.")
		.add(new Parameter("dns")
			.summary("DNS")
			.description("The new instance DNS")
			.format(Parameter.Format.TEXT)
			.optional(false)
			.min(3)
			.max(200))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code.")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.optional(false)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			String auth = request.content().get("headers").asString("authorization");
			if( !auth.startsWith("Bearer ") ) throw new HttpException(401, "Unauthorized");
			User.Type admin = checkCredentials(auth.substring(7), data.get("mfa"));

			Manager.of(Config.class).set(Security.class, "oidcissuer", "https://" + data.asString("dns"));
			Manager.of(Logger.class).audit(Security.class, "Instance DNS set to {} by {}", data.asString("dns"), admin.name());
			Manager.of(Snapshot.class).create("auto");

			return Data.map().put("success", true);
		})
		.url("/dns")
		.method("POST")
		;

	private static final Endpoint.Rest.Type destroy = new Endpoint.Rest() { }
		.template()
		.summary("Clear instance")
		.description("Removes all the user data of this instance, its storage and its snapshots, then restarts it empty. "
			+ "This is a quick sweep: a full clear is a redeployment.")
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code.")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.optional(false)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			String auth = request.content().get("headers").asString("authorization");
			if( !auth.startsWith("Bearer ") ) throw new HttpException(401, "Unauthorized");
			User.Type admin = checkCredentials(auth.substring(7), data.get("mfa"));
			
			// fails at once when the root storage is not available, before anything is scheduled
			Storage.Type root = Constants.rootStorage();
			Snapshot snapshots = Manager.of(Snapshot.class);
			
			// the last step of the shutdown: the whole snapshot store, wherever it is, then the whole root storage,
			// even when the snapshot store could not be cleared
			Lifecycle.after(Lifecycle.Phase.SHUTDOWN, () ->
			{
				try { snapshots.clear(); }
				catch(Exception e) { Manager.of(Logger.class).warning(uniqorn.Api.class, "Snapshot store not cleared by the clear: {}", e.getMessage()); }
				root.clear();
			});
			
			// the reboot drops the user data held in memory
			Manager.of(Logger.class).audit(Security.class, "Instance clear requested by {}", admin.name());
			Manager.of(Scheduler.class).in((time) -> { Boot.MAIN.interrupt(); }, 100);
			
			return Data.map().put("success", true);
		})
		.url("/clear")
		.method("DELETE")
		;
}
